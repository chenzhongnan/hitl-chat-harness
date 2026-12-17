package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 动态定时任务配置，对应数据库表 scheduled_task。
 *
 * <p>任务目标分为两类：{@code HANDLER} 调用实现 {@link cn.czn.agentscope.example.hitlchat.job.ScheduledTaskHandler}
 * 的 Spring Bean，{@code TOOL} 调用已注册的工具。执行频率由前端按「每日 / 每周 / 每月 / 间隔」选择，
 * 服务端统一转换为 cron 后落库。</p>
 */
@Data
public class ScheduledTask {

    public static final String TYPE_HANDLER = "HANDLER";

    public static final String TYPE_TOOL = "TOOL";

    private Long id;

    /**
     * 任务名称，全局唯一
     */
    private String name;

    /**
     * 目标类型：HANDLER=内置处理器，TOOL=工具
     */
    private String targetType = TYPE_HANDLER;

    /**
     * 执行目标：内置处理器的 Spring Bean 名称，或工具名称
     */
    private String handler;

    /**
     * 用途说明：告诉处理器或 Agent 该任务要完成什么
     */
    private String purpose;

    /**
     * 执行周期：DAILY / WEEKLY / MONTHLY / CUSTOM
     */
    private String frequency;

    /**
     * 重复间隔单位：NONE=不重复，MINUTES=每隔 N 分钟，HOURS=每隔 N 小时；
     * 与执行周期组合使用，表示从所选时间起按间隔重复到当天结束
     */
    private String intervalUnit;

    /**
     * 每日/每周/每月执行的分钟，0-59
     */
    private Integer minute;

    /**
     * 每日/每周/每月执行的小时，0-23
     */
    private Integer hour;

    /**
     * 每周执行的星期：1=周一 … 6=周六，7=周日
     */
    private Integer weekday;

    /**
     * 每月执行的日期，1-31
     */
    private Integer dayOfMonth;

    /**
     * 间隔执行的数值：分钟或小时
     */
    private Integer interval;

    /**
     * 频率的中文描述，由 cron 推导，仅用于接口返回
     */
    private String scheduleText;

    /**
     * Spring 6 段 cron 表达式：秒 分 时 日 月 周
     */
    private String cron;

    /**
     * 调度时区，默认 Asia/Shanghai
     */
    private String zone = "Asia/Shanghai";

    /**
     * 执行参数，JSON 文本，可为空；工具任务填写后直接调用工具，留空则由 Agent 按用途说明执行
     */
    private String params;

    /**
     * 结果推送用户：执行结果写入该用户的会话
     */
    private String notifyUserId;

    /**
     * 结果推送会话：执行结果写入该会话；为空时不推送
     */
    private String notifySessionId;

    /**
     * 是否启用失败重试
     */
    private Boolean retryEnabled = false;

    /**
     * 失败重试间隔（分钟）
     */
    private Integer retryIntervalMinutes = 5;

    /**
     * 最多重试次数（不含首次执行）
     */
    private Integer retryMaxTimes = 3;

    private Boolean enabled = true;

    /**
     * 最近一次执行开始时间
     */
    private LocalDateTime lastRunAt;

    /**
     * 最近一次执行状态：RUNNING / SUCCESS / FAILED
     */
    private String lastStatus;

    /**
     * 最近一次执行结果说明
     */
    private String lastMessage;

    /**
     * 下次预计执行时间
     */
    private LocalDateTime nextRunAt;

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 修改人
     */
    private String updatedBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
