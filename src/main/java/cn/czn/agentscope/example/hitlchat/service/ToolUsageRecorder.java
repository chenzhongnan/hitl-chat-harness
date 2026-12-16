package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.dto.McpServer;
import cn.czn.agentscope.example.hitlchat.repository.LocalApiToolRepository;
import cn.czn.agentscope.example.hitlchat.repository.McpServerRepository;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpTool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 记录 MCP 与本地 API 工具的最近一次执行情况。
 *
 * <p>Agent 对话通过事件流中的工具结果事件回调，定时任务的直接调用在
 * {@code AgentService#callToolDirectly} 中回调；结果写入配置表，
 * 供管理抽屉展示最近执行时间、状态与消息摘要。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ToolUsageRecorder {

    private static final int MAX_MESSAGE_LENGTH = 500;

    private final Toolkit toolkit;

    private final McpServerRepository mcpServerRepository;

    private final LocalApiToolRepository localApiToolRepository;

    /**
     * 记录一次工具执行结果；非 MCP / 本地 API 工具直接忽略。
     *
     * @param toolName 工具名
     * @param state    执行状态，空值按成功处理
     * @param message  输出内容，超长时截断
     */
    public void record(String toolName, ToolResultState state, String message) {
        if (!StringUtils.hasText(toolName)) {
            return;
        }
        // callTool 返回的结果块状态可能仍是 RUNNING，此时按成功记录
        String status = state == null || state == ToolResultState.RUNNING
                ? ToolResultState.SUCCESS.name() : state.name();
        String summary = summarize(message);
        try {
            if (toolkit.getTool(toolName) instanceof McpTool mcpTool) {
                String clientName = mcpTool.getClientName();
                for (McpServer server : mcpServerRepository.findAll()) {
                    if (("mcp-" + server.getId()).equals(clientName)) {
                        mcpServerRepository.updateLastRun(server.getId(), status, summary);
                        return;
                    }
                }
                return;
            }
            localApiToolRepository.findByName(toolName)
                    .ifPresent(config -> localApiToolRepository.updateLastRun(config.getId(), status, summary));
        } catch (Exception e) {
            log.warn("记录工具 [{}] 执行结果失败：{}", toolName, e.getMessage());
        }
    }

    private String summarize(String message) {
        String text = String.valueOf(message == null ? "" : message)
                .replaceAll("\\s+", " ")
                .trim();
        if (text.length() > MAX_MESSAGE_LENGTH) {
            // 截断后补充省略号，总长度不超过列宽
            text = text.substring(0, MAX_MESSAGE_LENGTH - 1) + "…";
        }
        return text;
    }
}
