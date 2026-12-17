package cn.czn.agentscope.example.hitlchat.repository;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledTask;
import cn.czn.agentscope.example.hitlchat.dto.ScheduledTaskRunLog;
import cn.czn.agentscope.example.hitlchat.job.TaskSchedule;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 动态定时任务与执行日志的 MySQL 存取。
 *
 * <p>任务定义保存在 scheduled_task，每次执行写入 scheduled_task_run_log，
 * 同时回写任务表的最近执行状态与下次执行时间，便于前端展示。</p>
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class ScheduledTaskRepository {

    private static final String TASK_COLUMNS = "id, name, target_type, handler, purpose, cron, zone, params,"
            + " notify_user_id, notify_session_id, retry_enabled, retry_interval_minutes, retry_max_times,"
            + " enabled, last_run_at, last_status, last_message, next_run_at, created_at, updated_at";

    private static final String LOG_COLUMNS =
            "id, task_id, started_at, finished_at, status, message, retry_attempt, retry_max_times";

    private final JdbcTemplate jdbcTemplate;

    /**
     * 启动时确保任务表与日志表存在。
     */
    @PostConstruct
    public void initTables() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS scheduled_task ("
                    + " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',"
                    + " name VARCHAR(100) NOT NULL COMMENT '任务名称，全局唯一',"
                    + " target_type VARCHAR(16) NOT NULL DEFAULT 'HANDLER' COMMENT '目标类型：HANDLER/TOOL',"
                    + " handler VARCHAR(100) NOT NULL COMMENT '执行目标：处理器 Bean 名称或工具名称',"
                    + " purpose VARCHAR(500) NULL COMMENT '用途说明',"
                    + " cron VARCHAR(64) NOT NULL COMMENT 'Spring 6 段 cron 表达式',"
                    + " zone VARCHAR(32) NOT NULL DEFAULT 'Asia/Shanghai' COMMENT '调度时区',"
                    + " params TEXT NULL COMMENT '执行参数 JSON',"
                    + " notify_user_id VARCHAR(100) NULL COMMENT '结果推送用户',"
                    + " notify_session_id VARCHAR(200) NULL COMMENT '结果推送会话',"
                    + " retry_enabled TINYINT(1) NOT NULL DEFAULT 0 COMMENT '失败是否自动重试：1 是，0 否',"
                    + " retry_interval_minutes INT NOT NULL DEFAULT 5 COMMENT '失败重试间隔（分钟）',"
                    + " retry_max_times INT NOT NULL DEFAULT 3 COMMENT '最多重试次数',"
                    + " enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 停用',"
                    + " last_run_at DATETIME NULL COMMENT '最近执行开始时间',"
                    + " last_status VARCHAR(16) NULL COMMENT '最近执行状态：RUNNING/SUCCESS/FAILED',"
                    + " last_message VARCHAR(500) NULL COMMENT '最近执行结果说明',"
                    + " next_run_at DATETIME NULL COMMENT '下次预计执行时间',"
                    + " created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + " updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP"
                    + " ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + " PRIMARY KEY (id),"
                    + " UNIQUE KEY uk_scheduled_task_name (name)"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '动态定时任务'");
            ensureColumn("scheduled_task", "target_type",
                    "ALTER TABLE scheduled_task ADD COLUMN target_type VARCHAR(16) NOT NULL DEFAULT 'HANDLER'"
                            + " COMMENT '目标类型：HANDLER/TOOL' AFTER name");
            ensureColumn("scheduled_task", "purpose",
                    "ALTER TABLE scheduled_task ADD COLUMN purpose VARCHAR(500) NULL"
                            + " COMMENT '用途说明' AFTER handler");
            ensureColumn("scheduled_task", "notify_user_id",
                    "ALTER TABLE scheduled_task ADD COLUMN notify_user_id VARCHAR(100) NULL"
                            + " COMMENT '结果推送用户' AFTER params");
            ensureColumn("scheduled_task", "notify_session_id",
                    "ALTER TABLE scheduled_task ADD COLUMN notify_session_id VARCHAR(200) NULL"
                            + " COMMENT '结果推送会话' AFTER notify_user_id");
            ensureColumn("scheduled_task", "retry_enabled",
                    "ALTER TABLE scheduled_task ADD COLUMN retry_enabled TINYINT(1) NOT NULL DEFAULT 0"
                            + " COMMENT '失败是否自动重试：1 是，0 否' AFTER notify_session_id");
            ensureColumn("scheduled_task", "retry_interval_minutes",
                    "ALTER TABLE scheduled_task ADD COLUMN retry_interval_minutes INT NOT NULL DEFAULT 5"
                            + " COMMENT '失败重试间隔（分钟）' AFTER retry_enabled");
            ensureColumn("scheduled_task", "retry_max_times",
                    "ALTER TABLE scheduled_task ADD COLUMN retry_max_times INT NOT NULL DEFAULT 3"
                            + " COMMENT '最多重试次数' AFTER retry_interval_minutes");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS scheduled_task_run_log ("
                    + " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',"
                    + " task_id BIGINT UNSIGNED NOT NULL COMMENT '任务主键',"
                    + " started_at DATETIME NOT NULL COMMENT '开始时间',"
                    + " finished_at DATETIME NULL COMMENT '结束时间',"
                    + " status VARCHAR(16) NOT NULL COMMENT '状态：RUNNING/SUCCESS/FAILED',"
                    + " message LONGTEXT NULL COMMENT '执行结果说明',"
                    + " retry_attempt INT NOT NULL DEFAULT 0 COMMENT '重试序号，0 为正常执行',"
                    + " retry_max_times INT NOT NULL DEFAULT 0 COMMENT '最多重试次数',"
                    + " PRIMARY KEY (id),"
                    + " KEY idx_scheduled_task_run_log_task (task_id, started_at)"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '定时任务执行日志'");
            ensureColumn("scheduled_task_run_log", "retry_attempt",
                    "ALTER TABLE scheduled_task_run_log ADD COLUMN retry_attempt INT NOT NULL DEFAULT 0"
                            + " COMMENT '重试序号，0 为正常执行' AFTER message");
            ensureColumn("scheduled_task_run_log", "retry_max_times",
                    "ALTER TABLE scheduled_task_run_log ADD COLUMN retry_max_times INT NOT NULL DEFAULT 0"
                            + " COMMENT '最多重试次数' AFTER retry_attempt");
            ensureLogMessageLongText();
        } catch (Exception e) {
            log.warn("定时任务表不可用，请先执行 docs/mcp-mysql.sql 中的 scheduled_task 建表语句：{}",
                    e.getMessage());
        }
    }

    public List<ScheduledTask> findAll() {
        return jdbcTemplate.query("SELECT " + TASK_COLUMNS + " FROM scheduled_task ORDER BY id", this::mapTaskRow);
    }

    public List<ScheduledTask> findEnabled() {
        return jdbcTemplate.query("SELECT " + TASK_COLUMNS + " FROM scheduled_task WHERE enabled = 1 ORDER BY id",
                this::mapTaskRow);
    }

    public Optional<ScheduledTask> findById(long id) {
        return jdbcTemplate.query("SELECT " + TASK_COLUMNS + " FROM scheduled_task WHERE id = ?",
                        this::mapTaskRow, id)
                .stream()
                .findFirst();
    }

    public Optional<ScheduledTask> findByName(String name) {
        return jdbcTemplate.query("SELECT " + TASK_COLUMNS + " FROM scheduled_task WHERE name = ?",
                        this::mapTaskRow, name)
                .stream()
                .findFirst();
    }

    /**
     * 新增任务，返回数据库生成的主键。
     */
    public long insert(ScheduledTask task) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO scheduled_task (name, target_type, handler, purpose, cron, zone, params,"
                            + " notify_user_id, notify_session_id, retry_enabled, retry_interval_minutes,"
                            + " retry_max_times, enabled)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, task.getName());
            statement.setString(2, task.getTargetType());
            statement.setString(3, task.getHandler());
            statement.setString(4, task.getPurpose());
            statement.setString(5, task.getCron());
            statement.setString(6, task.getZone());
            statement.setString(7, task.getParams());
            statement.setString(8, task.getNotifyUserId());
            statement.setString(9, task.getNotifySessionId());
            statement.setBoolean(10, Boolean.TRUE.equals(task.getRetryEnabled()));
            statement.setInt(11, task.getRetryIntervalMinutes() == null ? 5 : task.getRetryIntervalMinutes());
            statement.setInt(12, task.getRetryMaxTimes() == null ? 3 : task.getRetryMaxTimes());
            statement.setBoolean(13, !Boolean.FALSE.equals(task.getEnabled()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    public int update(ScheduledTask task) {
        return jdbcTemplate.update(
                "UPDATE scheduled_task SET name = ?, target_type = ?, handler = ?, purpose = ?, cron = ?, zone = ?,"
                        + " params = ?, notify_user_id = ?, notify_session_id = ?, retry_enabled = ?,"
                        + " retry_interval_minutes = ?, retry_max_times = ?, enabled = ?"
                        + " WHERE id = ?",
                task.getName(), task.getTargetType(), task.getHandler(), task.getPurpose(), task.getCron(),
                task.getZone(), task.getParams(), task.getNotifyUserId(), task.getNotifySessionId(),
                Boolean.TRUE.equals(task.getRetryEnabled()),
                task.getRetryIntervalMinutes() == null ? 5 : task.getRetryIntervalMinutes(),
                task.getRetryMaxTimes() == null ? 3 : task.getRetryMaxTimes(),
                !Boolean.FALSE.equals(task.getEnabled()), task.getId());
    }

    /**
     * 切换启用状态；停用时清空下次执行时间。
     */
    public int setEnabled(long id, boolean enabled) {
        if (enabled) {
            return jdbcTemplate.update("UPDATE scheduled_task SET enabled = 1 WHERE id = ?", id);
        }
        return jdbcTemplate.update("UPDATE scheduled_task SET enabled = 0, next_run_at = NULL WHERE id = ?", id);
    }

    public int deleteById(long id) {
        return jdbcTemplate.update("DELETE FROM scheduled_task WHERE id = ?", id);
    }

    public int deleteLogs(long taskId) {
        return jdbcTemplate.update("DELETE FROM scheduled_task_run_log WHERE task_id = ?", taskId);
    }

    /**
     * 更新下次执行时间，null 表示不再执行。
     */
    public int updateNextRunAt(long id, LocalDateTime nextRunAt) {
        if (nextRunAt == null) {
            return jdbcTemplate.update("UPDATE scheduled_task SET next_run_at = NULL WHERE id = ?", id);
        }
        return jdbcTemplate.update("UPDATE scheduled_task SET next_run_at = ? WHERE id = ?",
                Timestamp.valueOf(nextRunAt), id);
    }

    /**
     * 回写按当前规则重新生成的 cron，用于兼容旧版表达式的历史任务。
     */
    public int updateCron(long id, String cron) {
        return jdbcTemplate.update("UPDATE scheduled_task SET cron = ? WHERE id = ?", cron, id);
    }

    /**
     * 标记任务开始执行。
     */
    public int markRunning(long id, LocalDateTime startedAt) {
        return jdbcTemplate.update(
                "UPDATE scheduled_task SET last_run_at = ?, last_status = 'RUNNING', last_message = NULL"
                        + " WHERE id = ?",
                Timestamp.valueOf(startedAt), id);
    }

    /**
     * 回写最近一次执行结果。
     */
    public int markFinished(long id, String status, String message) {
        return jdbcTemplate.update("UPDATE scheduled_task SET last_status = ?, last_message = ? WHERE id = ?",
                status, truncate(message, 500), id);
    }

    /**
     * 新增一条执行日志，状态初始为 RUNNING。
     */
    public long insertLog(long taskId, LocalDateTime startedAt, int retryAttempt, int retryMaxTimes) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO scheduled_task_run_log"
                            + " (task_id, started_at, status, retry_attempt, retry_max_times)"
                            + " VALUES (?, ?, 'RUNNING', ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, taskId);
            statement.setTimestamp(2, Timestamp.valueOf(startedAt));
            statement.setInt(3, retryAttempt);
            statement.setInt(4, retryMaxTimes);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    /**
     * 结束执行日志。
     */
    public int finishLog(long logId, String status, String message, LocalDateTime finishedAt) {
        return jdbcTemplate.update(
                "UPDATE scheduled_task_run_log SET status = ?, message = ?, finished_at = ? WHERE id = ?",
                status, truncate(message, 1000), Timestamp.valueOf(finishedAt), logId);
    }

    /**
     * 按任务倒序查询执行日志，可按开始时间区间过滤。
     *
     * @param start 起始时间（含），为 null 表示不限
     * @param end   结束时间（含），为 null 表示不限
     */
    public List<ScheduledTaskRunLog> findLogs(long taskId, LocalDateTime start,
                                             LocalDateTime end, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + LOG_COLUMNS
                + " FROM scheduled_task_run_log WHERE task_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        if (start != null) {
            sql.append(" AND started_at >= ?");
            args.add(Timestamp.valueOf(start));
        }
        if (end != null) {
            sql.append(" AND started_at <= ?");
            args.add(Timestamp.valueOf(end));
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), this::mapLogRow, args.toArray());
    }

    private ScheduledTask mapTaskRow(ResultSet resultSet, int rowNum) throws SQLException {
        ScheduledTask task = new ScheduledTask();
        task.setId(resultSet.getLong("id"));
        task.setName(resultSet.getString("name"));
        String targetType = resultSet.getString("target_type");
        task.setTargetType(targetType == null ? ScheduledTask.TYPE_HANDLER : targetType);
        task.setHandler(resultSet.getString("handler"));
        task.setPurpose(resultSet.getString("purpose"));
        task.setCron(resultSet.getString("cron"));
        task.setZone(resultSet.getString("zone"));
        task.setParams(resultSet.getString("params"));
        task.setNotifyUserId(resultSet.getString("notify_user_id"));
        task.setNotifySessionId(resultSet.getString("notify_session_id"));
        task.setRetryEnabled(resultSet.getBoolean("retry_enabled"));
        task.setRetryIntervalMinutes(resultSet.getInt("retry_interval_minutes"));
        task.setRetryMaxTimes(resultSet.getInt("retry_max_times"));
        task.setEnabled(resultSet.getBoolean("enabled"));
        task.setLastRunAt(toLocalDateTime(resultSet.getTimestamp("last_run_at")));
        task.setLastStatus(resultSet.getString("last_status"));
        task.setLastMessage(resultSet.getString("last_message"));
        task.setNextRunAt(toLocalDateTime(resultSet.getTimestamp("next_run_at")));
        task.setCreatedAt(toLocalDateTime(resultSet.getTimestamp("created_at")));
        task.setUpdatedAt(toLocalDateTime(resultSet.getTimestamp("updated_at")));
        TaskSchedule.fillFromCron(task);
        return task;
    }

    /**
     * 旧表升级：把执行日志的 message 列扩为 LONGTEXT，完整保存任务输出。
     */
    private void ensureLogMessageLongText() {
        try {
            String dataType = jdbcTemplate.queryForObject(
                    "SELECT DATA_TYPE FROM information_schema.columns"
                            + " WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
                    String.class, "scheduled_task_run_log", "message");
            if (dataType != null && !"longtext".equalsIgnoreCase(dataType)) {
                jdbcTemplate.execute("ALTER TABLE scheduled_task_run_log"
                        + " MODIFY COLUMN message LONGTEXT NULL COMMENT '执行结果说明'");
                log.info("定时任务日志表 message 列已升级为 LONGTEXT");
            }
        } catch (Exception e) {
            log.warn("升级定时任务日志表 message 列失败：{}", e.getMessage());
        }
    }

    /**
     * 旧表升级：列不存在时补上，已有数据保持默认值。
     */
    private void ensureColumn(String table, String column, String ddl) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.columns"
                            + " WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
                    Integer.class, table, column);
            if (count == null || count == 0) {
                jdbcTemplate.execute(ddl);
                log.info("定时任务表已新增列 {}.{}", table, column);
            }
        } catch (Exception e) {
            log.warn("检查或新增列 {}.{} 失败：{}", table, column, e.getMessage());
        }
    }

    private ScheduledTaskRunLog mapLogRow(ResultSet resultSet, int rowNum) throws SQLException {
        ScheduledTaskRunLog log = new ScheduledTaskRunLog();
        log.setId(resultSet.getLong("id"));
        log.setTaskId(resultSet.getLong("task_id"));
        log.setStartedAt(toLocalDateTime(resultSet.getTimestamp("started_at")));
        log.setFinishedAt(toLocalDateTime(resultSet.getTimestamp("finished_at")));
        log.setStatus(resultSet.getString("status"));
        log.setMessage(resultSet.getString("message"));
        log.setRetryAttempt(resultSet.getInt("retry_attempt"));
        log.setRetryMaxTimes(resultSet.getInt("retry_max_times"));
        return log;
    }

    private LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}
