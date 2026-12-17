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

    /**
     * 重试序号：0 表示正常执行，1 表示第 1 次重试
     */
    private Integer retryAttempt;

    /**
     * 任务配置的最多重试次数
     */
    private Integer retryMaxTimes;

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 修改人
     */
    private String updatedBy;
}
