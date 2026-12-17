package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledTask;
import cn.czn.agentscope.example.hitlchat.dto.ScheduledTaskRunLog;
import cn.czn.agentscope.example.hitlchat.job.DynamicTaskScheduler;
import cn.czn.agentscope.example.hitlchat.job.ScheduledTaskHandler;
import cn.czn.agentscope.example.hitlchat.repository.ScheduledTaskRepository;
import cn.czn.agentscope.example.hitlchat.service.AgentService;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 动态定时任务管理接口。
 *
 * <p>任务配置持久化在 MySQL，调度器运行期按 cron 注册；
 * 新增、修改、启停、删除都会即时同步到调度器，无需重启。</p>
 */
@RestController
@RequestMapping("/api/scheduled-tasks")
@RequiredArgsConstructor
public class ScheduledTaskController {

    private final ScheduledTaskRepository repository;

    private final DynamicTaskScheduler scheduler;

    private final ApplicationContext applicationContext;

    private final AgentService agentService;

    @GetMapping
    public List<ScheduledTask> list() {
        String user = UserContext.require();
        List<ScheduledTask> tasks = repository.findAllByCreator(user);
        // 服务重启或调度异常后自愈：过去的下次执行时间重新计算，缺失调度的补注册
        for (ScheduledTask task : tasks) {
            scheduler.ensureSchedule(task);
        }
        return tasks;
    }

    /**
     * 可选的执行目标：内置处理器与已注册工具，供前端下拉展示名称与说明。
     */
    @GetMapping("/targets")
    public Map<String, Object> targets() {
        Map<String, String> handlers = new LinkedHashMap<>();
        applicationContext.getBeansOfType(ScheduledTaskHandler.class)
                .forEach((name, handler) -> handlers.put(name, handler.description()));
        List<Map<String, Object>> tools = new ArrayList<>();
        for (Map<String, Object> tool : agentService.getSchedulableTools()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", tool.get("name"));
            item.put("description", tool.get("description"));
            item.put("sourceType", tool.get("sourceType"));
            tools.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handlers", handlers);
        result.put("tools", tools);
        return result;
    }

    /**
     * 新增任务，启用时立即注册调度。
     */
    @PostMapping
    public ResponseEntity<?> create(@RequestBody ScheduledTask task) {
        try {
            String user = UserContext.require();
            task.setId(null);
            task.setCreatedBy(user);
            task.setUpdatedBy(user);
            // 推送目标固定为创建人，避免任务结果写入他人的会话
            task.setNotifyUserId(user);
            scheduler.validate(task, null);
            long id = repository.insert(task);
            ScheduledTask saved = repository.findById(id).orElse(task);
            if (!Boolean.FALSE.equals(saved.getEnabled())) {
                scheduler.register(saved);
                saved = repository.findById(id).orElse(saved);
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(saved);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 修改任务：先取消旧调度，写库后按新配置重新注册。
     */
    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable("id") long id, @RequestBody ScheduledTask task) {
        try {
            String user = UserContext.require();
            ScheduledTask existing = requireOwned(id, user);
            task.setId(id);
            task.setCreatedBy(existing.getCreatedBy());
            task.setUpdatedBy(user);
            task.setNotifyUserId(user);
            if (task.getEnabled() == null) {
                task.setEnabled(existing.getEnabled());
            }
            scheduler.validate(task, id);
            scheduler.cancel(id);
            repository.update(task);
            ScheduledTask saved = repository.findById(id).orElse(task);
            if (!Boolean.FALSE.equals(saved.getEnabled())) {
                scheduler.register(saved);
                saved = repository.findById(id).orElse(saved);
            }
            return ResponseEntity.ok(saved);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 删除任务及其执行日志。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable("id") long id) {
        try {
            requireOwned(id, UserContext.require());
            scheduler.cancel(id);
            repository.deleteLogs(id);
            repository.deleteById(id);
            return ResponseEntity.ok(Map.of("id", id, "deleted", true));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 启用任务并注册调度。
     */
    @PostMapping("/{id}/enable")
    public ResponseEntity<?> enable(@PathVariable("id") long id) {
        try {
            ScheduledTask task = requireOwned(id, UserContext.require());
            repository.setEnabled(id, true);
            task.setEnabled(true);
            scheduler.register(task);
            return ResponseEntity.ok(repository.findById(id).orElse(task));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 停用任务并取消调度。
     */
    @PostMapping("/{id}/disable")
    public ResponseEntity<?> disable(@PathVariable("id") long id) {
        try {
            ScheduledTask task = requireOwned(id, UserContext.require());
            scheduler.cancel(id);
            repository.setEnabled(id, false);
            return ResponseEntity.ok(repository.findById(id).orElse(task));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 立即执行一次任务，异步提交后返回 202。
     */
    @PostMapping("/{id}/run")
    public ResponseEntity<?> run(@PathVariable("id") long id) {
        try {
            requireOwned(id, UserContext.require());
            scheduler.runNow(id);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("id", id, "accepted", true));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 查询任务执行日志，默认最近 50 条；可按开始、结束时间（精确到秒）过滤。
     */
    @GetMapping("/{id}/logs")
    public ResponseEntity<?> logs(@PathVariable("id") long id,
                                  @RequestParam(name = "limit", defaultValue = "50") int limit,
                                  @RequestParam(name = "start", required = false) String start,
                                  @RequestParam(name = "end", required = false) String end) {
        try {
            requireOwned(id, UserContext.require());
            LocalDateTime startAt = parseTime(start, "开始");
            LocalDateTime endAt = parseTime(end, "结束");
            if (startAt != null && endAt != null && startAt.isAfter(endAt)) {
                throw new IllegalArgumentException("开始时间不能晚于结束时间");
            }
            List<ScheduledTaskRunLog> logs = repository.findLogs(id, startAt, endAt,
                    Math.max(1, Math.min(limit, 200)));
            return ResponseEntity.ok(logs);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 读取任务并校验创建人；非本人任务按不存在处理，避免泄露他人数据。
     */
    private ScheduledTask requireOwned(long id, String user) {
        ScheduledTask task = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在：" + id));
        if (!user.equals(task.getCreatedBy())) {
            throw new IllegalArgumentException("任务不存在：" + id);
        }
        return task;
    }

    private LocalDateTime parseTime(String value, String label) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + "时间格式不正确，应为 yyyy-MM-ddTHH:mm:ss");
        }
    }

    private String errorMessage(Throwable error) {
        StringBuilder message = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (StringUtils.hasText(current.getMessage())) {
                message.append(current.getMessage());
            }
            current = current.getCause();
            if (current != null && message.length() > 0) {
                message.append(" <- ");
            }
        }
        return message.length() == 0 ? error.getClass().getSimpleName() : message.toString();
    }
}
