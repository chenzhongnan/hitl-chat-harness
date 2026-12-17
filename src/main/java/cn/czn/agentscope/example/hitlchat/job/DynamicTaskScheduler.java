package cn.czn.agentscope.example.hitlchat.job;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledNotification;
import cn.czn.agentscope.example.hitlchat.dto.ScheduledTask;
import cn.czn.agentscope.example.hitlchat.repository.ScheduledTaskRepository;
import cn.czn.agentscope.example.hitlchat.service.AgentService;
import cn.czn.agentscope.example.hitlchat.service.NotificationHub;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;

/**
 * 动态定时任务调度器。
 *
 * <p>启动时从 scheduled_task 加载启用中的任务并按 cron 注册到统一线程池，
 * 提供注册、取消、立即执行与参数校验能力，供 CRUD 接口在运行期调用。</p>
 *
 * <p>任务目标支持内置处理器（ScheduledTaskHandler）与已注册工具：
 * 工具任务填写参数时直接调用工具，参数留空则交给 Agent 按用途说明执行；
 * 执行结果可写入指定用户的会话并实时推送到前端。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DynamicTaskScheduler implements ApplicationRunner {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String DEFAULT_ZONE = "Asia/Shanghai";

    private final ThreadPoolTaskScheduler taskScheduler;

    private final ScheduledTaskRepository repository;

    private final ApplicationContext applicationContext;

    private final AgentService agentService;

    private final NotificationHub notificationHub;

    /**
     * 已注册任务：任务主键 -> 调度句柄
     */
    private final Map<Long, ScheduledFuture<?>> futures = new ConcurrentHashMap<>();

    /**
     * 执行中的任务主键，用于防止同一任务并发执行
     */
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    /**
     * 待执行的重试句柄：任务主键 -> 一次性重试调度
     */
    private final Map<Long, ScheduledFuture<?>> retryFutures = new ConcurrentHashMap<>();

    /**
     * 启动时加载所有任务：启用任务重新注册，停用任务清空过期的下次执行时间。
     */
    @Override
    public void run(ApplicationArguments args) {
        List<ScheduledTask> tasks;
        try {
            tasks = repository.findAll();
        } catch (Exception e) {
            log.warn("加载动态定时任务失败，跳过：{}", e.getMessage());
            return;
        }
        for (ScheduledTask task : tasks) {
            try {
                register(task);
            } catch (Exception e) {
                log.warn("动态定时任务 [{}] 注册失败：{}", task.getName(), e.getMessage());
            }
        }
        log.info("动态定时任务加载完成，已注册 {} 个", futures.size());
    }

    /**
     * 校验任务配置，非法时抛出 IllegalArgumentException。
     *
     * @param task     待校验任务
     * @param ignoreId 更新时忽略自身主键，新增传 null
     */
    public void validate(ScheduledTask task, Long ignoreId) {
        if (task == null) {
            throw new IllegalArgumentException("任务不能为空");
        }
        String name = trimToNull(task.getName());
        if (name == null) {
            throw new IllegalArgumentException("任务名称不能为空");
        }
        if (name.length() > 100) {
            throw new IllegalArgumentException("任务名称不能超过 100 个字符");
        }
        task.setName(name);

        String targetType = trimToNull(task.getTargetType());
        targetType = targetType == null ? ScheduledTask.TYPE_HANDLER : targetType.toUpperCase();
        if (!ScheduledTask.TYPE_HANDLER.equals(targetType) && !ScheduledTask.TYPE_TOOL.equals(targetType)) {
            throw new IllegalArgumentException("目标类型只能是 HANDLER 或 TOOL");
        }
        task.setTargetType(targetType);

        String handler = trimToNull(task.getHandler());
        if (handler == null) {
            throw new IllegalArgumentException(ScheduledTask.TYPE_TOOL.equals(targetType)
                    ? "请选择要执行的工具"
                    : "请选择要执行的处理器");
        }
        if (handler.length() > 100) {
            throw new IllegalArgumentException("执行目标名称不能超过 100 个字符");
        }
        if (ScheduledTask.TYPE_HANDLER.equals(targetType)) {
            checkHandler(handler);
        } else if (!agentService.isSchedulableTool(handler)) {
            throw new IllegalArgumentException("工具不存在或不可用于定时任务：" + handler
                    + "（仅支持 MCP、本地 API 与业务工具，危险工具除外）");
        }
        task.setHandler(handler);

        String purpose = trimToNull(task.getPurpose());
        if (purpose == null) {
            throw new IllegalArgumentException("用途说明不能为空，请说明该任务要完成什么");
        }
        if (purpose.length() > 500) {
            throw new IllegalArgumentException("用途说明不能超过 500 个字符");
        }
        task.setPurpose(purpose);

        String cron = TaskSchedule.resolveCron(task);
        try {
            CronExpression.parse(cron);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("执行频率不合法：" + cron + "（" + e.getMessage() + "）");
        }
        task.setCron(cron);

        String zone = trimToNull(task.getZone());
        if (zone == null) {
            zone = DEFAULT_ZONE;
        }
        try {
            ZoneId.of(zone);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("时区不合法：" + zone);
        }
        task.setZone(zone);

        String params = trimToNull(task.getParams());
        if (params != null) {
            JsonNode root;
            try {
                root = OBJECT_MAPPER.readTree(params);
            } catch (Exception e) {
                throw new IllegalArgumentException("params 不是合法的 JSON：" + e.getMessage());
            }
            if (ScheduledTask.TYPE_TOOL.equals(targetType) && !root.isObject()) {
                throw new IllegalArgumentException("工具参数必须是 JSON 对象，例如 {\"month\":\"2026-12\"}");
            }
        }
        task.setParams(params);

        String notifyUserId = trimToNull(task.getNotifyUserId());
        if (notifyUserId != null && notifyUserId.length() > 100) {
            throw new IllegalArgumentException("推送用户不能超过 100 个字符");
        }
        task.setNotifyUserId(notifyUserId);

        String notifySessionId = trimToNull(task.getNotifySessionId());
        if (notifySessionId != null && notifySessionId.length() > 200) {
            throw new IllegalArgumentException("推送会话不能超过 200 个字符");
        }
        task.setNotifySessionId(notifySessionId);

        task.setRetryEnabled(Boolean.TRUE.equals(task.getRetryEnabled()));
        int retryInterval = task.getRetryIntervalMinutes() == null ? 5 : task.getRetryIntervalMinutes();
        if (retryInterval < 1 || retryInterval > 1440) {
            throw new IllegalArgumentException("失败重试间隔应为 1-1440 分钟");
        }
        task.setRetryIntervalMinutes(retryInterval);
        int retryMaxTimes = task.getRetryMaxTimes() == null ? 3 : task.getRetryMaxTimes();
        if (retryMaxTimes < 1 || retryMaxTimes > 10) {
            throw new IllegalArgumentException("最多重试次数应为 1-10 次");
        }
        task.setRetryMaxTimes(retryMaxTimes);

        repository.findByNameAndCreator(name, task.getCreatedBy()).ifPresent(existing -> {
            if (ignoreId == null || !existing.getId().equals(ignoreId)) {
                throw new IllegalArgumentException("任务名称已存在：" + name);
            }
        });

        if (task.getEnabled() == null) {
            task.setEnabled(true);
        }
    }

    private void checkHandler(String handler) {
        Object bean;
        try {
            bean = applicationContext.getBean(handler);
        } catch (NoSuchBeanDefinitionException e) {
            throw new IllegalArgumentException("处理器不存在：" + handler
                    + "（请填写实现 ScheduledTaskHandler 的 Spring Bean 名称）");
        }
        if (!(bean instanceof ScheduledTaskHandler)) {
            throw new IllegalArgumentException("处理器 " + handler + " 未实现 ScheduledTaskHandler");
        }
    }

    /**
     * 注册任务：先取消旧句柄，再按 cron 重新调度并回写下次执行时间。
     */
    public void register(ScheduledTask task) {
        cancel(task.getId());
        if (Boolean.FALSE.equals(task.getEnabled())) {
            // 停用任务不保留旧的下次执行时间，避免重启后仍显示过去时间
            repository.updateNextRunAt(task.getId(), null);
            task.setNextRunAt(null);
            return;
        }
        String zone = trimToNull(task.getZone());
        task.setZone(zone == null ? DEFAULT_ZONE : zone);
        if (!StringUtils.hasText(task.getCron())) {
            throw new IllegalStateException("任务缺少 cron 表达式：" + task.getName());
        }
        // 频率字段存在时按当前规则重新生成 cron，让旧版 m/N 写法的分钟间隔立即生效
        String cron = TaskSchedule.resolveCron(task);
        if (!cron.equals(task.getCron())) {
            repository.updateCron(task.getId(), cron);
            task.setCron(cron);
        }
        ZoneId zoneId = ZoneId.of(task.getZone());
        ScheduledFuture<?> future = taskScheduler.schedule(() -> doExecute(task.getId()),
                new CronTrigger(cron, zoneId));
        if (future == null) {
            throw new IllegalStateException("任务调度注册失败：" + task.getName());
        }
        futures.put(task.getId(), future);
        updateNextRunAt(task);
        log.info("动态定时任务已注册：{} [{}]，{}，cron={}，时区={}",
                task.getName(), task.getId(), task.getScheduleText(), cron, task.getZone());
    }

    /**
     * 校正任务的下次执行时间：停用任务清空时间，启用任务缺失调度时补注册，
     * 时间已经过去的重新计算，避免服务重启后展示旧时间或漏调度。
     */
    public LocalDateTime ensureSchedule(ScheduledTask task) {
        if (task == null || task.getId() == null) {
            return null;
        }
        try {
            if (Boolean.FALSE.equals(task.getEnabled())) {
                if (task.getNextRunAt() != null) {
                    repository.updateNextRunAt(task.getId(), null);
                    task.setNextRunAt(null);
                }
                return null;
            }
            // 调度句柄缺失（重启后注册失败等）时先补注册，注册会重算下次执行时间
            if (!futures.containsKey(task.getId())) {
                register(task);
                return task.getNextRunAt();
            }
            LocalDateTime next = task.getNextRunAt();
            if (next != null && !next.isBefore(LocalDateTime.now())) {
                return next;
            }
            LocalDateTime recomputed = computeNextRunAt(task);
            repository.updateNextRunAt(task.getId(), recomputed);
            task.setNextRunAt(recomputed);
            return recomputed;
        } catch (Exception e) {
            log.warn("校正任务 [{}] 下次执行时间失败：{}", task.getName(), e.getMessage());
            return task.getNextRunAt();
        }
    }

    /**
     * 取消任务调度（不删除数据库记录）。
     */
    public void cancel(long taskId) {
        ScheduledFuture<?> future = futures.remove(taskId);
        if (future != null) {
            future.cancel(false);
        }
        ScheduledFuture<?> retry = retryFutures.remove(taskId);
        if (retry != null) {
            retry.cancel(false);
        }
    }

    /**
     * 立即执行一次任务，异步提交。
     */
    public void runNow(long taskId) {
        taskScheduler.execute(() -> doExecute(taskId));
    }

    /**
     * 执行任务，记录运行日志与状态，并按配置推送结果。
     */
    private void doExecute(long taskId) {
        doExecute(taskId, 0);
    }

    /**
     * 执行任务；retryAttempt 为当前是第几次重试，0 表示定时或手动触发的首次执行。
     */
    private void doExecute(long taskId, int retryAttempt) {
        if (!running.add(taskId)) {
            log.warn("任务 [{}] 上一次执行尚未结束，本次跳过", taskId);
            return;
        }
        LocalDateTime startedAt = LocalDateTime.now();
        ScheduledTask task = null;
        long logId = 0L;
        boolean retryScheduled = false;
        try {
            task = repository.findById(taskId).orElse(null);
            if (task == null) {
                cancel(taskId);
                return;
            }
            if (retryAttempt > 0 && Boolean.FALSE.equals(task.getEnabled())) {
                log.info("任务 [{}] 已停用，取消待执行的重试", task.getName());
                return;
            }
            logId = repository.insertLog(taskId, startedAt, Math.max(0, retryAttempt),
                    task.getRetryMaxTimes() == null ? 0 : Math.max(0, task.getRetryMaxTimes()),
                    task.getCreatedBy());
            repository.markRunning(taskId, startedAt);

            ExecutionResult execution = executeTarget(task);
            String result = StringUtils.hasText(execution.text()) ? execution.text() : "执行成功";
            String pushStatus = pushResult(task, execution);
            long cost = Duration.between(startedAt, LocalDateTime.now()).toMillis();
            String suffix = "（" + pushStatus + "，" + cost + " ms）";
            // 重试执行时在本次结果中标注是第几次重试
            String attemptNote = attemptNote(task, retryAttempt);
            // 任务卡片只展示摘要，执行日志完整保存本次输出
            String summary = truncate(result, 400) + attemptNote + suffix;
            repository.markFinished(taskId, "SUCCESS", summary);
            repository.finishLog(logId, "SUCCESS", result + attemptNote + "\n\n" + suffix, LocalDateTime.now());
            log.info("任务 [{}] 执行成功，{}", task.getName(), pushStatus);
        } catch (Throwable e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("任务 [{}] 执行失败{}", task == null ? taskId : task.getName(),
                    retryAttempt > 0 ? "（重试第 " + retryAttempt + " 次）" : "", e);
            String retryNote = retryNote(task, retryAttempt);
            String attemptNote = attemptNote(task, retryAttempt);
            try {
                repository.markFinished(taskId, "FAILED", truncate(message + attemptNote + retryNote, 400));
                if (logId > 0) {
                    repository.finishLog(logId, "FAILED", message + attemptNote + retryNote,
                            LocalDateTime.now());
                }
                if (!retryNote.isEmpty()) {
                    int interval = Math.max(1, task.getRetryIntervalMinutes() == null
                            ? 1 : task.getRetryIntervalMinutes());
                    scheduleRetry(taskId, retryAttempt + 1, interval);
                    // 下次执行时间跟随重试时间展示，避免仍显示 cron 的下一次时间
                    LocalDateTime retryAt = LocalDateTime.now().plusMinutes(interval);
                    repository.updateNextRunAt(taskId, retryAt);
                    task.setNextRunAt(retryAt);
                    retryScheduled = true;
                }
            } catch (Exception ex) {
                log.warn("记录任务 [{}] 失败状态时出错：{}", taskId, ex.getMessage());
            }
        } finally {
            running.remove(taskId);
            // 已安排重试时保留重试时间，不再被 cron 的下次执行时间覆盖
            if (!retryScheduled && task != null && !Boolean.FALSE.equals(task.getEnabled())) {
                updateNextRunAt(task);
            }
        }
    }

    /**
     * 失败后的重试提示；未开启重试、任务已停用或已达上限时返回空串。
     * 只描述后续动作，重试次数由本次执行结果中的 {@link #attemptNote} 标注。
     */
    private String retryNote(ScheduledTask task, int retryAttempt) {
        if (task == null || Boolean.FALSE.equals(task.getEnabled())
                || !Boolean.TRUE.equals(task.getRetryEnabled())) {
            return "";
        }
        int maxTimes = task.getRetryMaxTimes() == null ? 0 : task.getRetryMaxTimes();
        if (retryAttempt >= maxTimes) {
            return "";
        }
        int interval = Math.max(1, task.getRetryIntervalMinutes() == null ? 1 : task.getRetryIntervalMinutes());
        return "；将在 " + interval + " 分钟后重试";
    }

    /**
     * 本次执行的重试序号标记；首次正常执行返回空串。
     */
    private String attemptNote(ScheduledTask task, int retryAttempt) {
        if (retryAttempt <= 0) {
            return "";
        }
        int maxTimes = task == null || task.getRetryMaxTimes() == null
                ? retryAttempt : task.getRetryMaxTimes();
        return "（重试第 " + retryAttempt + "/" + maxTimes + " 次）";
    }

    /**
     * 延迟提交一次重试执行；任务停用或删除后由执行入口自行跳过。
     */
    private void scheduleRetry(long taskId, int nextAttempt, int intervalMinutes) {
        ScheduledFuture<?> future = taskScheduler.schedule(
                () -> doExecute(taskId, nextAttempt),
                Instant.now().plus(Duration.ofMinutes(intervalMinutes)));
        if (future != null) {
            retryFutures.put(taskId, future);
        }
    }

    /**
     * 按目标类型执行：内置处理器直接调用，工具任务按是否填写参数选择直调或 Agent 执行。
     *
     * @param sessionUpdated 结果已由目标自己写入任务会话时为 true，避免推送时重复写入
     */
    private ExecutionResult executeTarget(ScheduledTask task) throws Exception {
        if (ScheduledTask.TYPE_TOOL.equals(task.getTargetType())) {
            Map<String, Object> params = readParams(task.getParams());
            if (!params.isEmpty()) {
                return new ExecutionResult(agentService.callToolDirectly(task.getHandler(), params), false);
            }
            String text = agentService.runAgentTask(task.getId(), task.getNotifyUserId(),
                    task.getName(), task.getPurpose(), task.getParams());
            return new ExecutionResult(text, true);
        }
        Object bean = applicationContext.getBean(task.getHandler());
        if (!(bean instanceof ScheduledTaskHandler handler)) {
            throw new IllegalStateException("处理器 " + task.getHandler() + " 未实现 ScheduledTaskHandler");
        }
        return new ExecutionResult(handler.execute(task.getParams()), false);
    }

    /**
     * 任务执行结果：文本内容 + 是否已写入任务会话。
     */
    private record ExecutionResult(String text, boolean sessionUpdated) {
    }

    /**
     * 把结果写入推送会话并广播通知。
     *
     * <p>工具任务的会话固定为 task-&lt;id&gt;-&lt;任务名&gt;，与任务一一对应；
     * 工具任务由模型直接在该会话中运行，结果已在会话里，无需补写；
     * 内置处理器任务仍写入任务配置的推送会话。</p>
     */
    private String pushResult(ScheduledTask task, ExecutionResult execution) {
        String notifyUserId = trimToNull(task.getNotifyUserId());
        boolean toolTask = ScheduledTask.TYPE_TOOL.equals(task.getTargetType());
        String sessionId = toolTask
                ? agentService.taskSessionIdFor(task.getId(), task.getName())
                : trimToNull(task.getNotifySessionId());
        if (notifyUserId == null || sessionId == null) {
            return "未配置推送";
        }
        boolean delivered = execution.sessionUpdated() || agentService.appendTaskResult(
                notifyUserId, sessionId, task.getName(), task.getPurpose(), execution.text());
        notificationHub.publish(new ScheduledNotification(
                task.getId(),
                task.getName(),
                task.getTargetType(),
                task.getHandler(),
                notifyUserId,
                sessionId,
                truncate(execution.text(), 2000),
                delivered,
                LocalDateTime.now()));
        return delivered ? "已推送至会话 " + sessionId : "目标会话正在对话，结果未写入";
    }

    private Map<String, Object> readParams(String params) {
        if (!StringUtils.hasText(params)) {
            return Map.of();
        }
        try {
            Map<String, Object> value = OBJECT_MAPPER.readValue(params, new TypeReference<Map<String, Object>>() {
            });
            return value == null ? Map.of() : value;
        } catch (Exception e) {
            throw new IllegalArgumentException("params 不是合法的 JSON 对象：" + e.getMessage());
        }
    }

    /**
     * 按当前时间计算并回写下次执行时间。
     */
    private void updateNextRunAt(ScheduledTask task) {
        LocalDateTime next = computeNextRunAt(task);
        task.setNextRunAt(next);
        repository.updateNextRunAt(task.getId(), next);
    }

    /**
     * 按任务 cron 与时区计算当前时间之后的下次执行时间，无法计算时返回 null。
     */
    private LocalDateTime computeNextRunAt(ScheduledTask task) {
        try {
            if (!StringUtils.hasText(task.getCron())) {
                return null;
            }
            String zone = trimToNull(task.getZone());
            ZoneId zoneId = ZoneId.of(zone == null ? DEFAULT_ZONE : zone);
            ZonedDateTime next = CronExpression.parse(TaskSchedule.resolveCron(task))
                    .next(ZonedDateTime.now(zoneId));
            return next == null ? null : next.toLocalDateTime();
        } catch (Exception e) {
            log.warn("计算任务 [{}] 下次执行时间失败：{}", task.getName(), e.getMessage());
            return null;
        }
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength) + "...";
    }
}
