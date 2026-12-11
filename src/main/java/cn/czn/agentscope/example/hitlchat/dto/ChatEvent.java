package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Getter;

import java.util.List;
import java.util.Map;

/*该类如何使用待确定*/
@Getter
public class ChatEvent {

    /** Event type: TEXT, TOOL_USE, TOOL_RESULT, TOOL_CONFIRM, ERROR, COMPLETE. */
    private String type;

    /** Text content for TEXT events. */
    private String content;

    /** Tool name for TOOL_USE/TOOL_RESULT events. */
    private String toolName;

    /** Tool ID for TOOL_USE/TOOL_RESULT events. */
    private String toolId;

    /** Tool input parameters for TOOL_USE events. */
    private Map<String, Object> toolInput;

    /** Tool result for TOOL_RESULT events. */
    private String toolResult;

    /** Tool execution state for TOOL_RESULT events, e.g. SUCCESS / ERROR. */
    private String toolState;

    /** Underlying AgentScope event this ChatEvent was converted from. */
    private String source;

    /** Pending tool calls for TOOL_CONFIRM events. */
    private List<Map<String, Object>> pendingToolCalls;

    /** Error message for ERROR events. */
    private String error;

    /** Indicates if this is incremental content. */
    private boolean incremental;

    public ChatEvent() {}

    public static ChatEvent text(String content, boolean incremental) {
        ChatEvent event = new ChatEvent();
        event.type = "TEXT";
        event.content = content;
        event.incremental = incremental;
        return event;
    }

    public static ChatEvent toolUse(String toolId, String toolName, Map<String, Object> input) {
        ChatEvent event = new ChatEvent();
        event.type = "TOOL_USE";
        event.toolId = toolId;
        event.toolName = toolName;
        event.toolInput = input;
        return event;
    }

    public static ChatEvent toolResult(String toolId, String toolName, String result, String state) {
        ChatEvent event = new ChatEvent();
        event.type = "TOOL_RESULT";
        event.toolId = toolId;
        event.toolName = toolName;
        event.toolResult = result;
        event.toolState = state;
        return event;
    }

    /** 危险工具待确认：携带待执行的工具调用，前端据此弹出确认卡片。 */
    public static ChatEvent toolConfirm(List<Map<String, Object>> pendingToolCalls) {
        ChatEvent event = new ChatEvent();
        event.type = "TOOL_CONFIRM";
        event.pendingToolCalls = pendingToolCalls;
        return event;
    }

    /** 记录该事件由哪个 AgentScope 事件转换而来，供前端标注来源。 */
    public ChatEvent withSource(String source) {
        this.source = source;
        return this;
    }

    /** 对话过程中的异常，转成事件返回前端，避免 SSE 直接中断。 */
    public static ChatEvent error(String message) {
        ChatEvent event = new ChatEvent();
        event.type = "ERROR";
        event.error = message;
        return event;
    }

    /** 本轮事件流正常结束标记。 */
    public static ChatEvent complete() {
        ChatEvent event = new ChatEvent();
        event.type = "COMPLETE";
        return event;
    }

}
