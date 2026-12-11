package cn.czn.agentscope.example.hitlchat.hook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/**
 * 危险工具确认中间件：工具执行前拦截，命中危险工具时挂起 agent，等待用户确认。
 *
 * <p>命中时把待执行的工具调用标记为 {@link ToolCallState#ASKING}，并发出
 * {@link RequireUserConfirmEvent}（前端据此弹出确认卡片）与
 * {@link RequestStopEvent}（携 {@link GenerateReason#PERMISSION_ASKING} 结束本次运行）。
 *
 * <p>用户确认后，用同一 agent 再调用一次 {@code streamEvents/call}，并在消息 metadata 中
 * 携带 {@link Msg#METADATA_CONFIRM_RESULTS}（元素为 {@code ConfirmResult}）即可继续执行。
 */
public class ToolConfirmationHook implements MiddlewareBase {

    private final Set<String> dangerousTools;

    /**
     * 使用指定的危险工具列表创建中间件。
     *
     * @param dangerousTools 需要人工确认的工具名
     */
    public ToolConfirmationHook(Set<String> dangerousTools) {
        this.dangerousTools = new CopyOnWriteArraySet<>();
        if (dangerousTools != null) {
            this.dangerousTools.addAll(dangerousTools);
        }
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        List<ToolUseBlock> dangerousCalls =
                input.toolCalls().stream()
                        .filter(toolCall -> dangerousTools.contains(toolCall.getName()))
                        .filter(toolCall -> toolCall.getState() != ToolCallState.ALLOWED)
                        .toList();

        if (dangerousCalls.isEmpty()) {
            return next.apply(input);
        }

        markToolCallsAsking(ctx, dangerousCalls);
        return Flux.just(
                new RequireUserConfirmEvent(null, dangerousCalls),
                new RequestStopEvent(
                        "Dangerous tool requires user confirmation",
                        GenerateReason.PERMISSION_ASKING));
    }

    /**
     * 把待确认的工具调用在 AgentState 中标记为 ASKING，便于后续确认时定位。
     */
    private void markToolCallsAsking(RuntimeContext ctx, List<ToolUseBlock> dangerousCalls) {
        if (ctx == null || ctx.getAgentState() == null || dangerousCalls.isEmpty()) {
            return;
        }
        Set<String> askingIds =
                dangerousCalls.stream().map(ToolUseBlock::getId).collect(Collectors.toSet());
        List<Msg> context = ctx.getAgentState().contextMutable();
        for (int i = context.size() - 1; i >= 0; i--) {
            Msg msg = context.get(i);
            if (msg.getRole() != MsgRole.ASSISTANT) {
                continue;
            }
            boolean hasMatch =
                    msg.getContent().stream()
                            .anyMatch(
                                    block ->
                                            block instanceof ToolUseBlock toolUse
                                                    && askingIds.contains(toolUse.getId()));
            if (!hasMatch) {
                continue;
            }
            List<ContentBlock> updatedContent =
                    msg.getContent().stream()
                            .map(
                                    block ->
                                            block instanceof ToolUseBlock toolUse
                                                            && askingIds.contains(
                                                                    toolUse.getId())
                                                    ? toolUse.withState(ToolCallState.ASKING)
                                                    : block)
                            .toList();
            context.set(i, msg.withContent(updatedContent));
            return;
        }
    }
}
