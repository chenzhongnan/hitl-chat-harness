package cn.czn.agentscope.example.hitlchat.job;

import cn.czn.agentscope.example.hitlchat.service.WorkspaceSessionStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 会话清理处理器，供动态定时任务调用。
 *
 * <p>参数为 JSON，可指定保留天数，例如 {@code {"retentionDays":30}}；
 * 未指定时使用 {@code jobs.session-cleanup.retention-days} 配置值。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkspaceSessionCleanupHandler implements ScheduledTaskHandler {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final WorkspaceSessionStore workspaceSessionStore;

    @Value("${jobs.session-cleanup.retention-days:30}")
    private int defaultRetentionDays;

    @Override
    public String execute(String paramsJson) {
        int retentionDays = resolveRetentionDays(paramsJson);
        long start = System.currentTimeMillis();
        int deleted = workspaceSessionStore.cleanupExpiredSessions(retentionDays);
        long cost = System.currentTimeMillis() - start;
        log.info("会话清理完成：保留 {} 天，删除 {} 个过期会话，耗时 {} ms", retentionDays, deleted, cost);
        return "会话清理完成：保留 " + retentionDays + " 天，删除 " + deleted + " 个过期会话，耗时 " + cost + " ms";
    }

    @Override
    public String description() {
        return "清理工作区中超过保留天数的会话目录，可通过 params 指定 retentionDays";
    }

    private int resolveRetentionDays(String paramsJson) {
        if (!StringUtils.hasText(paramsJson)) {
            return defaultRetentionDays;
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(paramsJson);
            JsonNode value = root.get("retentionDays");
            if (value == null || value.isNull()) {
                return defaultRetentionDays;
            }
            int days = value.asInt();
            if (days <= 0) {
                throw new IllegalArgumentException("retentionDays 必须大于 0");
            }
            return days;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("参数解析失败：" + e.getMessage(), e);
        }
    }
}
