package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

import java.util.List;

/**
 * 危险工具确认请求。
 */
@Data
public class ChatConfirmRequest {

    private String userId;

    private String sessionId;

    /** true=同意执行，false=拒绝并终止本次对话 */
    private boolean approved;

    /** 需要确认的工具调用 ID；为空时处理全部待确认调用 */
    private List<String> toolCallIds;
}
