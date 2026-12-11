-- MCP 服务配置持久化 SQL
-- 数据库：hitl_chat，用户名：root（密码在 application.yaml 中配置）
-- 首次启动应用前，先在本文件所在目录执行本脚本，或直接在 MySQL 客户端逐条执行。

-- 1. 创建数据库
CREATE DATABASE IF NOT EXISTS hitl_chat
    DEFAULT CHARACTER SET utf8mb4
    COLLATE utf8mb4_general_ci;

USE hitl_chat;

-- 2. 创建 MCP 服务表
-- transport 取值：stdio / sse / http
-- args、env、query_params、enable_tools 均以 JSON 文本保存
-- category 对应 auth_config.category，连接时据此动态获取 token（为空表示不带鉴权）
CREATE TABLE IF NOT EXISTS mcp_server (
    id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    name          VARCHAR(64)     NOT NULL COMMENT 'MCP 名称，全局唯一',
    transport     VARCHAR(16)     NOT NULL COMMENT '传输方式：stdio/sse/http',
    command       VARCHAR(255)    NULL COMMENT 'STDIO 启动命令',
    args          TEXT            NULL COMMENT 'STDIO 启动参数 JSON 数组，如 ["-y","server"]',
    env           TEXT            NULL COMMENT 'STDIO 环境变量 JSON 对象，如 {"KEY":"VALUE"}',
    url           VARCHAR(512)    NULL COMMENT 'SSE/HTTP 服务地址',
    category      VARCHAR(32)     NULL COMMENT '认证类别，对应 auth_config.category',
    query_params  TEXT            NULL COMMENT 'SSE/HTTP 查询参数 JSON 对象',
    enable_tools  TEXT            NULL COMMENT '启用的工具名 JSON 数组，为空表示全部启用',
    enabled       TINYINT(1)      NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 停用',
    retry_count   INT             NOT NULL DEFAULT 3 COMMENT '连接失败重试次数',
    created_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_mcp_server_name (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = 'MCP 服务配置';

-- 3. 真实可用的示例：DeepWiki 公共 MCP（Streamable HTTP，无需鉴权）
--    已在当前环境验证可连接，注册后可用工具：read_wiki_structure、read_wiki_contents、ask_wiki_question
--    对话示例：请使用 DeepWiki 查询 GitHub 仓库 facebook/react 的文档结构
INSERT INTO mcp_server (name, transport, url, query_params, enabled)
VALUES ('deepwiki', 'http', 'https://mcp.deepwiki.com/mcp', '{}', 1)
ON DUPLICATE KEY UPDATE
    transport = VALUES(transport),
    url = VALUES(url),
    query_params = VALUES(query_params),
    enabled = VALUES(enabled);

-- 其他模式示例（按需取消注释，并替换为真实可用的服务）
-- STDIO：需要 Node.js >= 24，且允许本机启动 npx
-- INSERT INTO mcp_server (name, transport, command, args, env)
-- VALUES ('filesystem', 'stdio', 'npx',
--         '["-y","@modelcontextprotocol/server-filesystem","D:\\\\workspace_cloud"]', '{}');

-- SSE：替换为真实的 SSE MCP 地址
-- INSERT INTO mcp_server (name, transport, url, query_params)
-- VALUES ('my-sse', 'sse', 'https://your-mcp-host/sse', '{}');

-- ============================================================
-- 4. 本地 API 工具表
-- 每个配置会注册成一个可直接被大模型调用的工具。
-- params 为 JSON 数组，元素格式：
--   {"name":"orderNo","type":"string","required":true,"in":"query","description":"订单号"}
-- in 取值：query / body / path；path 参数在 url 中用 {orderNo} 占位。
-- ============================================================
CREATE TABLE IF NOT EXISTS local_api_tool (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    name        VARCHAR(64)     NOT NULL COMMENT '工具名称，全局唯一，建议英文标识符',
    description TEXT            NOT NULL COMMENT '工具描述，说明何时调用、参数如何提取',
    method      VARCHAR(8)      NOT NULL DEFAULT 'GET' COMMENT '请求方法：GET/POST/PUT/PATCH/DELETE',
    url         VARCHAR(1024)   NOT NULL COMMENT '接口地址，可包含 {param} 路径占位符',
    category    VARCHAR(32)     NULL COMMENT '认证类别，对应 auth_config.category',
    params      TEXT            NULL COMMENT '参数定义 JSON 数组',
    enabled     TINYINT(1)      NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 停用',
    created_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_local_api_tool_name (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '本地系统 API 工具配置';

-- ============================================================
-- 5. 认证配置表
-- 按类别（一线通 / 其它）多行维护 token，category 唯一；token 由前端手工填写。
-- 应用启动时会尝试自动建表与迁移，此处的语句用于手动初始化或排查。
-- ============================================================
CREATE TABLE IF NOT EXISTS auth_config (
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    category   VARCHAR(32)     NOT NULL COMMENT '类别：一线通 / 其它',
    token      TEXT            NULL COMMENT '鉴权 token（手工维护）',
    updated_at DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_auth_config_category (category)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '认证配置';



