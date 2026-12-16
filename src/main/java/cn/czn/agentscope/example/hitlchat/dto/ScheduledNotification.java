package cn.czn.agentscope.example.hitlchat.dto;

import java.time.LocalDateTime;

/**
 * 定时任务执行完成后的实时通知，通过 SSE 推送到前端。
 *
 * @param taskId       任务主键
 * @param taskName     任务名称
 * @param targetType   目标类型：HANDLER / TOOL
 * @param target       执行目标名称
 * @param notifyUserId 推送用户
 * @param sessionId    推送会话，前端可据此打开会话
 * @param result       执行结果摘要
 * @param delivered    结果是否已写入会话
 * @param createdAt    完成时间
 */
public record ScheduledNotification(Long taskId,
                                    String taskName,
                                    String targetType,
                                    String target,
                                    String notifyUserId,
                                    String sessionId,
                                    String result,
                                    boolean delivered,
                                    LocalDateTime createdAt) {
}
