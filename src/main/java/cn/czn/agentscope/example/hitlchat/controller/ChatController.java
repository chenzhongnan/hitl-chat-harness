package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.ChatConfirmRequest;
import cn.czn.agentscope.example.hitlchat.dto.ChatEvent;
import cn.czn.agentscope.example.hitlchat.dto.ChatRequest;
import cn.czn.agentscope.example.hitlchat.dto.ToolDangerousRequest;
import cn.czn.agentscope.example.hitlchat.service.AgentService;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import io.agentscope.core.event.TextBlockDeltaEvent;
import lombok.AllArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

@AllArgsConstructor
@RestController
@RequestMapping("/api")
public class ChatController {

    private final AgentService agentService;

    /**
     * 未传用户标识时使用的默认用户
     */
    private static final String DEFAULT_USER_ID = "default";

    /**
     * 未传会话标识时使用的默认会话
     */
    private static final String DEFAULT_SESSION_ID = "default";


    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ChatEvent>> chatEvents(@RequestBody ChatRequest chatRequest) {
        //获取sessionId，避免空值
        String sessionId = chatRequest.getSessionId();
        String userId = chatRequest.getUserId();
        //如果未传递用户标识，使用默认用户
            userId = resolveUserId(userId);
        //如果未传递会话标识，使用默认会话
            sessionId = resolveSessionId(sessionId);

        return agentService.chat(chatRequest.getModelType(),
                        userId,
                        sessionId,
                        chatRequest.getMessage())
                .map(e -> ServerSentEvent.<ChatEvent>builder().data(e).build())
                .doOnNext(e -> System.out.print(e.data() == null || e.data().getContent() == null
                        ? "" : e.data().getContent()))
                .doOnComplete(() -> System.out.println());
    }

    /*此方法为使用Apifox测试使用，进阶为传递ChatRequest*/
    /*@PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ChatEvent>> chatEvents(String modelType, String message) {
        return agentService.chat(modelType, message)
                .map(e -> ServerSentEvent.<ChatEvent>builder().data(e).build())
                .doOnNext(e -> System.out.print(e.data() == null || e.data().getContent() == null
                        ? "" : e.data().getContent()))
                .doOnComplete(() -> System.out.println());
    }*/

    /*此方法为原始chat方法，目前使用ChatEvent类型的流式输出方法*/
    /*@PostMapping("/chat")
    public String chat(String modelType, String message) {
        HarnessAgent agent = agentService.createAgent(modelType);
        return agent.call(Msg.builder().textContent(message).build()).block().getTextContent();
    }*/

    /*此接口方法与chatByStream方法相同，只是返回值不同，chatByStream方法返回的是ServerSentEvent<String>，而chatStream方法返回的是String，用于测试*/
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStream(@RequestBody ChatRequest chatRequest) {
        //获取sessionId，避免空值
        //如果未传递用户标识，使用默认用户
        //如果未传递会话标识，使用默认会话
        String sessionId = resolveSessionId(chatRequest.getSessionId());
        String userId = resolveUserId(chatRequest.getUserId());
        return agentService.createAgent(chatRequest.getModelType(), userId, sessionId, chatRequest.getMessage())
                .streamEvents(chatRequest.getMessage())
                .filter(TextBlockDeltaEvent.class::isInstance)
                .map(event -> ((TextBlockDeltaEvent) event).getDelta())
                .doOnNext(delta -> System.out.print(delta))   // 每收到一段就打印，不换行
                .doOnComplete(() -> System.out.println());    // 结束后换行;
    }

    /*该接口方法对应AgentService中的chatByStreamOld方法，因agent.stream(Msg)已弃用，故此接口方法也已弃用，可用下面的chatByStream方法替代*/
    /*@PostMapping(value = "/chatByStreamOld", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatByStreamOld(String modelType, String question) {
        return agentService.chatByStreamOld(modelType, question)
                .map(v -> ServerSentEvent.<String>builder().data(v).build());
    }*/

    /*该接口方法对应AgentService中的chatByStream方法，用于测试，返回的是ServerSentEvent<String>，包含delta字段*/
    @PostMapping(value = "/chatByStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatByStream(@RequestBody ChatRequest chatRequest) {
        //获取sessionId，避免空值
        //如果未传递用户标识，使用默认用户
        //如果未传递会话标识，使用默认会话
        String sessionId = resolveSessionId(chatRequest.getSessionId());
        String userId = resolveUserId(chatRequest.getUserId());

        return agentService.chatByStream(chatRequest.getModelType(), chatRequest.getMessage(), userId, sessionId)
                .doOnNext(delta -> System.out.print(delta))   // 每收到一段就打印，不换行
                .doOnComplete(() -> System.out.println());    // 结束后换行
    }

    @GetMapping("/getTools")
    public ResponseEntity<List<Map<String, Object>>> getTools() {
        return ResponseEntity.ok(agentService.getToolNames());
    }

    /**
     * 勾选/取消勾选危险工具：结果持久化到工作区，刷新页面或重启系统后仍保留
     */
    @PostMapping("/tools/dangerous")
    public ResponseEntity<Map<String, Object>> setDangerous(@RequestBody ToolDangerousRequest request) {
        boolean updated = agentService.setDangerousTool(request.getToolName(), request.isDangerous());
        if (!updated) {
            return ResponseEntity.badRequest().body(Map.of("error", "未知工具：" + request.getToolName()));
        }
        return ResponseEntity.ok(Map.of(
                "toolName", request.getToolName(),
                "dangerous", request.isDangerous()));
    }

    /**
     * 危险工具确认：同意则继续执行工具与后续对话，拒绝则终止本次对话
     */
    @PostMapping(value = "/chat/confirm", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ChatEvent>> confirm(@RequestBody ChatConfirmRequest request) {
        String userId = resolveUserId(request.getUserId());
        String sessionId = resolveSessionId(request.getSessionId());
        return agentService.confirm(userId, sessionId, request.isApproved(), request.getToolCallIds())
                .map(e -> ServerSentEvent.<ChatEvent>builder().data(e).build());
    }

    /**
     * 查询等待确认的危险工具调用，用于页面刷新后恢复确认卡片
     */
    @GetMapping("/chat/pending")
    public ResponseEntity<List<Map<String, Object>>> pending(
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "sessionId", required = false) String sessionId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        //如果未传递会话标识，使用默认会话
        sessionId = resolveSessionId(sessionId);
        return ResponseEntity.ok(agentService.pendingConfirmations(userId, sessionId));
    }

    /**
     * 按 sessionId 返回workspace中的会话历史，供前端恢复对话
     */
    @GetMapping("/session/sessionHistory")
    public List<Map<String, String>> sessionHistory(
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "sessionId") String sessionId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        //如果未传递会话标识，使用默认会话
        sessionId = resolveSessionId(sessionId);
        return agentService.getSessionHistory(userId, sessionId);
    }

    /**
     * 按 userId 返回workspace中的会话列表，供前端左侧历史列表使用
     */
    @GetMapping("/session/sessionList")
    public List<Map<String, Object>> sessionList(
            @RequestParam(name = "userId", required = false) String userId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        return agentService.getSessionList(userId);
    }

    /**
     * 按 userId 删除workspace中的单个会话；服务端不存在时也返回成功，由前端清除本地记录
     */
    @DeleteMapping("/session/deleteSession")
    public Map<String, Object> deleteSession(@RequestParam(name = "userId", required = false) String userId,
                                             @RequestParam(name = "sessionId") String sessionId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        //如果未传递会话标识，使用默认会话
        sessionId = resolveSessionId(sessionId);
        return Map.of("userId", userId, "sessionId", sessionId, "deleted", agentService.deleteSession(userId, sessionId));
    }

    /**
     * 按 userId 清空workspace中的全部会话  
     */
    @DeleteMapping("/session/clearSessions")
    public Map<String, Object> clearSessions(@RequestParam(name = "userId", required = false) String userId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        return Map.of("userId", userId, "deleted", agentService.clearSessions(userId));
    }

    /**
     * 按 userId 中断workspace中的当前会话的运行
     */
    @PostMapping("/chat/interrupt")
    public Map<String, Object> interrupt(@RequestParam(name = "userId", required = false) String userId,
                                         @RequestParam(name = "sessionId") String sessionId) {
        //如果未传递用户标识，使用默认用户
        userId = resolveUserId(userId);
        //如果未传递会话标识，使用默认会话
        sessionId = resolveSessionId(sessionId);
        boolean interrupted = agentService.interrupt(userId, sessionId);
        return Map.of("userId",userId,"sessionId", sessionId, "interrupted", interrupted);
    }
    private String resolveUserId(String userId) {
        // 身份以服务端 token 为准，忽略前端传入值，避免伪造他人会话
        return UserContext.require();
    }
    private String resolveSessionId(String sessionId) {
        return StringUtils.hasText(sessionId) ? sessionId : DEFAULT_SESSION_ID;
    }
}
