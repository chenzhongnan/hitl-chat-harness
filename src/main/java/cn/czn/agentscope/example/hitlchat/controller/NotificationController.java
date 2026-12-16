package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledNotification;
import cn.czn.agentscope.example.hitlchat.service.NotificationHub;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 定时任务实时通知接口。
 *
 * <p>前端建立长连接后，任务执行完成会立即收到 {@code scheduled-task} 事件，
 * 无需轮询任务列表；每 25 秒发送一次心跳，避免代理断开空闲连接。</p>
 */
@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationHub notificationHub;

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ScheduledNotification>> stream(
            @RequestParam(name = "userId", required = false) String userId) {
        Flux<ServerSentEvent<ScheduledNotification>> events = notificationHub.stream()
                .filter(notification -> StringUtils.hasText(userId)
                        && userId.equals(notification.notifyUserId()))
                .map(notification -> ServerSentEvent.<ScheduledNotification>builder()
                        .id(String.valueOf(notification.taskId()))
                        .event("scheduled-task")
                        .data(notification)
                        .build());
        Flux<ServerSentEvent<ScheduledNotification>> heartbeat = Flux.interval(Duration.ofSeconds(25))
                .map(seq -> ServerSentEvent.<ScheduledNotification>builder()
                        .comment("keep-alive")
                        .build());
        return Flux.merge(events, heartbeat);
    }
}
