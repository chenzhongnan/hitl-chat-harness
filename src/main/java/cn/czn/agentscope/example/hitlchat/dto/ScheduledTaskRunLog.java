package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 定时任务单次执行记录，对应数据库表 scheduled_task_run_log。
 */
@Data
public class ScheduledTaskRunLog {

    private Long id;

    private Long taskId;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    /**
     * 执行状态：RUNNING / SUCCESS / FAILED
     */
    private String status;

    /**
     * 执行结果说明，失败时为异常信息
     */
    private String message;
}
