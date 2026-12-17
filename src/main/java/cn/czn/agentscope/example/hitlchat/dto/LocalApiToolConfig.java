package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地系统 API 工具配置。
 *
 * <p>每条配置会注册成一个 Agent 工具，由大模型在对话中按 description 自主决定是否调用。</p>
 */
@Data
public class LocalApiToolConfig {

    private Long id;

    /**
     * 工具名称，全局唯一，需符合标识符格式
     */
    private String name;

    /**
     * 工具描述，说明何时调用、参数如何从用户原话提取
     */
    private String description;

    /**
     * 请求方法：GET/POST/PUT/PATCH/DELETE
     */
    private String method = "GET";

    /**
     * 接口地址，可包含 {param} 路径占位符
     */
    private String url;

    /**
     * 认证类别，对应 auth_config 表中的 category；调用前按类别动态获取 token
     */
    private String category;

    /**
     * 参数定义
     */
    private List<ApiParam> params = new ArrayList<>();

    private Boolean enabled = true;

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

    @Data
    public static class ApiParam {

        private String name;

        /**
         * string / integer / number / boolean
         */
        private String type = "string";

        private Boolean required = false;

        /**
         * query / body / path
         */
        private String in = "query";

        private String description;
    }
}
