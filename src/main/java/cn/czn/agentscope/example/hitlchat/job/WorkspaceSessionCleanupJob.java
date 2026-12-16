package cn.czn.agentscope.example.hitlchat.job;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 固定任务：按配置的 cron 清理过期会话目录。
 *
 * <p>实际清理逻辑位于 {@link WorkspaceSessionCleanupHandler}，本类只负责固定调度；
 * 动态定时任务也可以直接使用该处理器。可用 {@code jobs.session-cleanup.enabled=false} 关闭本固定任务。</p>
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jobs.session-cleanup.enabled", havingValue = "true", matchIfMissing = true)
public class WorkspaceSessionCleanupJob {

    private final WorkspaceSessionCleanupHandler cleanupHandler;

    @Scheduled(cron = "${jobs.session-cleanup.cron:0 30 2 * * *}",
            zone = "${jobs.zone:Asia/Shanghai}")
    public void cleanup() {
        cleanupHandler.execute(null);
    }
}
