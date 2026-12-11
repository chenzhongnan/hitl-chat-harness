package cn.czn.agentscope.example.hitlchat.tool;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClient;

/**
 * 代码内置的本地系统工具。
 *
 * <p>工具会注册到共享 {@code Toolkit}，模型在 ReAct 循环中根据 name、description 和参数 schema
 * 自行决定是否调用；工具内部发起 HTTP 请求，把响应作为工具结果回传，由模型继续推理。</p>
 */
@Slf4j
public class LocalSystemTools {

    /** 单次返回内容上限，避免超长响应占满模型上下文 */
    private static final int MAX_RESULT_LENGTH = 20000;

    private final RestClient client;

    public LocalSystemTools(RestClient.Builder builder, String baseUrl) {
        this.client = builder.baseUrl(baseUrl).build();
    }

    @Tool(name = "query_local_order",
            description = "当用户询问本地系统中的订单、库存、客户信息时调用。"
                    + "参数 keyword 为用户提到的订单号、客户名称等关键词；"
                    + "如果接口没有查到数据，如实告知用户未查询到，不要编造结果。")
    public ToolResultBlock queryOrder(
            @ToolParam(name = "keyword", description = "订单号或客户名称，例如 SO20261204001") String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return ToolResultBlock.error("参数 keyword 不能为空");
        }
        try {
            String json = client.get()
                    .uri(uri -> uri.path("/api/orders")
                            .queryParam("keyword", keyword)
                            .build())
                    .retrieve()
                    .body(String.class);
            return ToolResultBlock.text(truncate(json));
        } catch (Exception e) {
            log.warn("调用本地系统接口失败：keyword={}", keyword, e);
            return ToolResultBlock.error("本地系统接口调用失败：" + e.getMessage());
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_RESULT_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_RESULT_LENGTH) + "\n...（结果过长已截断）";
    }
}
