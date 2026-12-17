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
    last_run_at   DATETIME        NULL COMMENT '最近一次工具执行时间',
    last_status   VARCHAR(16)     NULL COMMENT '最近执行状态：SUCCESS/ERROR/DENIED/INTERRUPTED',
    last_message  VARCHAR(500)    NULL COMMENT '最近执行结果摘要',
    created_by    VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '创建人',
    updated_by    VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '修改人',
    created_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_mcp_server_name (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = 'MCP 服务配置';

-- 已有 mcp_server 表时，应用启动会自动补充以下列；手工升级可执行：
-- ALTER TABLE mcp_server ADD COLUMN last_run_at DATETIME NULL COMMENT '最近一次工具执行时间';
-- ALTER TABLE mcp_server ADD COLUMN last_status VARCHAR(16) NULL COMMENT '最近执行状态';
-- ALTER TABLE mcp_server ADD COLUMN last_message VARCHAR(500) NULL COMMENT '最近执行结果摘要';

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
    last_run_at DATETIME        NULL COMMENT '最近一次工具执行时间',
    last_status VARCHAR(16)     NULL COMMENT '最近执行状态：SUCCESS/ERROR/DENIED/INTERRUPTED',
    last_message VARCHAR(500)   NULL COMMENT '最近执行结果摘要',
    created_by  VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '创建人',
    updated_by  VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '修改人',
    created_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_local_api_tool_name (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '本地系统 API 工具配置';

-- 已有 local_api_tool 表时，应用启动会自动补充以下列；手工升级可执行：
-- ALTER TABLE local_api_tool ADD COLUMN last_run_at DATETIME NULL COMMENT '最近一次工具执行时间';
-- ALTER TABLE local_api_tool ADD COLUMN last_status VARCHAR(16) NULL COMMENT '最近执行状态';
-- ALTER TABLE local_api_tool ADD COLUMN last_message VARCHAR(500) NULL COMMENT '最近执行结果摘要';

-- ============================================================
-- 5. 认证配置表
-- 按（创建人, 类别）多行维护 token；不同用户可各自维护自己的 token。
-- 当前用户取「一线通」类别中最新且未过期 token 的 user_name。
-- 应用启动时会尝试自动建表与迁移，此处的语句用于手动初始化或排查。
-- ============================================================
CREATE TABLE IF NOT EXISTS auth_config (
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    category   VARCHAR(32)     NOT NULL COMMENT '类别：一线通 / 其它',
    token      TEXT            NULL COMMENT '鉴权 token（手工维护）',
    created_by VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '创建人',
    updated_by VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '修改人',
    updated_at DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_auth_config_creator_category (created_by, category)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '认证配置';

-- ============================================================
-- 6. 动态定时任务表
-- handler 填写实现 ScheduledTaskHandler 的 Spring Bean 名称，调度器按名称解析执行。
-- cron 为 Spring 6 段表达式（秒 分 时 日 月 周），时区默认为 Asia/Shanghai。
-- 应用启动时会尝试自动建表，此处的语句用于手动初始化或排查。
-- ============================================================
CREATE TABLE IF NOT EXISTS scheduled_task (
    id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    name              VARCHAR(100)    NOT NULL COMMENT '任务名称，全局唯一',
    target_type       VARCHAR(16)     NOT NULL DEFAULT 'HANDLER' COMMENT '目标类型：HANDLER=内置处理器，TOOL=工具',
    handler           VARCHAR(100)    NOT NULL COMMENT '执行目标：处理器 Spring Bean 名称或工具名称',
    purpose           VARCHAR(500)    NULL COMMENT '用途说明：该任务要完成什么',
    cron              VARCHAR(64)     NOT NULL COMMENT 'Spring 6 段 cron 表达式（由执行频率自动生成）',
    zone              VARCHAR(32)     NOT NULL DEFAULT 'Asia/Shanghai' COMMENT '调度时区',
    params            TEXT            NULL COMMENT '执行参数 JSON；工具任务留空时由 Agent 按用途说明执行',
    notify_user_id    VARCHAR(100)    NULL COMMENT '结果推送用户',
    notify_session_id VARCHAR(200)    NULL COMMENT '结果推送会话，为空时不推送',
    retry_enabled     TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '失败是否自动重试：1 是，0 否',
    retry_interval_minutes INT        NOT NULL DEFAULT 5 COMMENT '失败重试间隔（分钟）',
    retry_max_times   INT             NOT NULL DEFAULT 3 COMMENT '最多重试次数（不含首次执行）',
    enabled           TINYINT(1)      NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 停用',
    last_run_at       DATETIME        NULL COMMENT '最近执行开始时间',
    last_status       VARCHAR(16)     NULL COMMENT '最近执行状态：RUNNING/SUCCESS/FAILED',
    last_message      VARCHAR(500)    NULL COMMENT '最近执行结果说明',
    next_run_at       DATETIME        NULL COMMENT '下次预计执行时间',
    created_by        VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '创建人',
    updated_by        VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '修改人',
    created_at        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_scheduled_task_creator_name (created_by, name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '动态定时任务';
-- 说明：已有 scheduled_task 表时，应用启动会自动补充 target_type / purpose /
-- notify_user_id / notify_session_id / retry_* / created_by / updated_by 等列，
-- 并把任务名唯一键从 name 改为 (created_by, name)，无需手工执行 ALTER。

-- ============================================================
-- 7. 定时任务执行日志表
-- ============================================================
CREATE TABLE IF NOT EXISTS scheduled_task_run_log (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    task_id     BIGINT UNSIGNED NOT NULL COMMENT '任务主键',
    started_at  DATETIME        NOT NULL COMMENT '开始时间',
    finished_at DATETIME        NULL COMMENT '结束时间',
    status      VARCHAR(16)     NOT NULL COMMENT '状态：RUNNING/SUCCESS/FAILED',
    message     LONGTEXT        NULL COMMENT '执行结果说明（完整输出，含失败堆栈信息）',
    retry_attempt   INT         NOT NULL DEFAULT 0 COMMENT '重试序号，0 为正常执行',
    retry_max_times INT         NOT NULL DEFAULT 0 COMMENT '最多重试次数',
    created_by      VARCHAR(128) NOT NULL DEFAULT '' COMMENT '创建人',
    updated_by      VARCHAR(128) NOT NULL DEFAULT '' COMMENT '修改人',
    PRIMARY KEY (id),
    KEY idx_scheduled_task_run_log_task (task_id, started_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '定时任务执行日志';

-- 旧版本若把 message 建成 VARCHAR(1000)，应用启动会自动升级为 LONGTEXT；手工升级可执行：
-- ALTER TABLE scheduled_task_run_log MODIFY COLUMN message LONGTEXT NULL COMMENT '执行结果说明';



