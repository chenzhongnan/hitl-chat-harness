package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 服务配置，对应数据库表 mcp_server。
 *
 * <p>支持的传输方式：
 * <ul>
 *     <li>stdio：本地进程，使用 command、args、env</li>
 *     <li>sse：Server-Sent Events，使用 url、category、queryParams</li>
 *     <li>http：Streamable HTTP，使用 url、category、queryParams</li>
 * </ul>
 */
@Data
public class McpServer {

    private Long id;

    /**
     * MCP 名称，仅用于展示；注册工具时的客户端名前缀为 mcp-{id}
     */
    private String name;

    /**
     * 传输方式：stdio / sse / http
     */
    private String transport;

    /**
     * STDIO 启动命令
     */
    private String command;

    /**
     * STDIO 启动参数
     */
    private List<String> args = new ArrayList<>();

    /**
     * STDIO 环境变量
     */
    private Map<String, String> env = new LinkedHashMap<>();

    /**
     * SSE/HTTP 服务地址
     */
    private String url;

    /**
     * 认证类别，对应 auth_config 表中的 category；连接时按类别动态获取 token
     */
    private String category;

    /**
     * SSE/HTTP 查询参数
     */
    private Map<String, String> queryParams = new LinkedHashMap<>();

    /**
     * 需要启用的远端工具名；为空表示全部启用
     */
    private List<String> enableTools = new ArrayList<>();

    /**
     * 是否启用；停用的 MCP 不会在启动时注册
     */
    private Boolean enabled = true;

    /**
     * 连接失败时的重试次数，0 表示不重试
     */
    private Integer retryCount = 3;

    /**
     * 运行时已注册的工具名，仅用于前端展示，不持久化
     */
    private List<String> tools = new ArrayList<>();

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 修改人
     */
    private String updatedBy;

    /**
     * 创建时间，用于列表展示与时间段筛选
     */
    private LocalDateTime createdAt;

    /**
     * 最近一次工具调用时间
     */
    private LocalDateTime lastRunAt;

    /**
     * 最近一次调用状态：SUCCESS / ERROR / DENIED / INTERRUPTED
     */
    private String lastStatus;

    /**
     * 最近一次调用结果摘要
     */
    private String lastMessage;
}
