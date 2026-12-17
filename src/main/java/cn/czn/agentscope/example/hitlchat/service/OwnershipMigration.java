package cn.czn.agentscope.example.hitlchat.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 存量数据归属迁移：把没有创建人的历史数据回填为当前有效 token 的用户。
 *
 * <p>当前没有有效 token 时跳过；更新 token 后由保存接口再次触发。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OwnershipMigration {

    private static final List<String> TABLES = List.of(
            "mcp_server", "local_api_tool", "auth_config", "scheduled_task");

    private final JdbcTemplate jdbcTemplate;

    private final AuthTokenService authTokenService;

    @EventListener(ApplicationReadyEvent.class)
    public void backfillOnStartup() {
        backfill();
    }

    /**
     * 回填 created_by / updated_by 为空的记录，按表幂等执行。
     */
    public void backfill() {
        Optional<String> activeUser = authTokenService.activeUserName();
        if (activeUser.isEmpty()) {
            log.info("跳过创建人回填：当前没有有效 Token");
            return;
        }
        String user = activeUser.get();
        int total = 0;
        for (String table : TABLES) {
            try {
                total += jdbcTemplate.update(
                        "UPDATE " + table + " SET created_by = ? WHERE created_by IS NULL OR created_by = ''",
                        user);
                jdbcTemplate.update(
                        "UPDATE " + table + " SET updated_by = ? WHERE updated_by IS NULL OR updated_by = ''",
                        user);
            } catch (Exception e) {
                log.warn("回填表 {} 的创建人失败：{}", table, e.getMessage());
            }
        }
        try {
            jdbcTemplate.update("UPDATE scheduled_task_run_log l JOIN scheduled_task t ON l.task_id = t.id"
                    + " SET l.created_by = t.created_by, l.updated_by = t.created_by"
                    + " WHERE l.created_by IS NULL OR l.created_by = ''");
        } catch (Exception e) {
            log.warn("回填任务日志创建人失败：{}", e.getMessage());
        }
        log.info("创建人回填完成：{} 条，用户 {}", total, user);
    }
}
