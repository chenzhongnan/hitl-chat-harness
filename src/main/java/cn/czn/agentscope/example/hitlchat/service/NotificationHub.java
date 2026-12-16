package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledNotification;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * 定时任务通知广播。
 *
 * <p>调度器执行完成后发布通知，SSE 接口按用户过滤后推送给浏览器；
 * 没有订阅者时直接丢弃，不影响任务执行。</p>
 */
@Slf4j
@Component
public class NotificationHub {

    private final Sinks.Many<ScheduledNotification> sink =
            Sinks.many().multicast().directBestEffort();

    public void publish(ScheduledNotification notification) {
        if (notification == null) {
            return;
        }
        Sinks.EmitResult result = sink.tryEmitNext(notification);
        if (result.isFailure()) {
            log.debug("定时任务通知发送失败：{}（{}）", notification.taskName(), result);
        }
    }

    public Flux<ScheduledNotification> stream() {
        return sink.asFlux();
    }
}
