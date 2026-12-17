package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.dto.ChatEvent;
import cn.czn.agentscope.example.hitlchat.dto.LocalApiToolConfig;
import cn.czn.agentscope.example.hitlchat.dto.McpServer;
import cn.czn.agentscope.example.hitlchat.hook.ToolConfirmationHook;
import cn.czn.agentscope.example.hitlchat.prompt.AgentPrompts;
import cn.czn.agentscope.example.hitlchat.repository.LocalApiToolRepository;
import cn.czn.agentscope.example.hitlchat.repository.McpServerRepository;
import cn.czn.agentscope.example.hitlchat.tool.HttpApiTool;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpTool;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.ollama.OllamaChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;


@RequiredArgsConstructor
@Service
@Slf4j
public class AgentService {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * Agent 名称，同时作为工作区会话记忆的一级目录
     */
    public static final String AGENT_NAME = "HITL CHAT";

    private static final String STATE_KEY = "agent_state";

    /**
     * 定时任务执行时使用的专用用户，避免占用真实用户的会话列表
     */
    private static final String SCHEDULER_USER_ID = "__scheduler__";

    /**
     * 辅助工具：调用成功也不代表任务所需数据获取成功，统计成功工具时忽略
     */
    private static final Set<String> AUXILIARY_TOOLS = Set.of("get_current_time", "get_random_number");

    /**
     * 定时任务的模型执行会话后缀：执行与展示分离，
     * 执行会话每轮重置，展示会话保留用户追问上下文。
     */

    /**
     * 会话压缩摘要提示词：Harness 默认模板为英文，这里改为中文结构化摘要，
     * 确保压缩后仍保留任务目标、关键数据、结论、待办与约束。
     * {messages} 由 Harness 替换为待压缩的对话内容。
     */
    private static final String COMPACTION_SUMMARY_PROMPT = """
            你是会话上下文提取助手。请用简体中文读取下面的对话记录，提炼继续完成当前任务所必需的信息。
            只输出摘要正文，不要输出客套话或对摘要本身的说明。

            按以下结构输出，没有内容的项写“无”：

            ## 用户目标
            用户的核心诉求、已明确的筛选条件与口径（时间范围、车型、办事处等）。

            ## 关键数据与结论
            已查到的关键数字、分组结果、字段原值；注明数据来源工具与统计口径。数字必须与原文一致，不得改写或估算。

            ## 已完成
            已执行的查询、已确认的结论、已交付的内容。

            ## 进行中与待办
            尚未完成的步骤、待确认的问题、下一步该做什么。

            ## 约束与偏好
            用户明确要求的格式、规则与禁止项（如时间节点只原样转述、价格取车辆级字段等）。

            ## 参考信息
            相关文件路径、会话 ID、工具名等可定位信息。

            <messages>
            {messages}
            </messages>
            """;

    /**
     * MCP 工具在框架内默认非只读，每次调用都会返回 ASK；危险工具确认由
     * {@link ToolConfirmationHook} 按前端勾选的清单处理，因此这里关闭框架侧的权限弹窗。
     */
    private static final PermissionContextState PERMISSION_CONTEXT =
            PermissionContextState.builder()
                    .mode(PermissionMode.BYPASS)
                    .build();


    /**
     * 会话运行时状态与历史消息全部持久化到工作区，不使用内存会话存储
     */
    private final Map<String, HarnessAgent> runningAgent = new ConcurrentHashMap<>();

    /**
     * 工作区 Markdown 会话记忆
     */
    private final WorkspaceSessionStore workspaceSessionStore;

    private final OllamaChatModel ollamaChatModel;

    private final OpenAIChatModel openAIChatModel;

    private final DashScopeChatModel dashScopeChatModel;

    private final Toolkit toolkit;

    /**
     * MCP 与本地工具均归属到创建人，组装 Agent 时按当前用户裁剪工具集
     */
    private final McpServerRepository mcpServerRepository;

    private final LocalApiToolRepository localApiToolRepository;

    /**
     * 记录 MCP / 本地 API 工具的最近执行情况
     */
    private final ToolUsageRecorder toolUsageRecorder;

    /**
     * 危险工具清单：前端可勾选，持久化到工作区，重启后保留
     */
    private final DangerousToolStore dangerousToolStore;

    /**
     * 工作区根目录：Harness 从 AGENTS.md、knowledge/KNOWLEDGE.md、MEMORY.md 注入上下文，
     * 并从 skills 目录加载技能包
     */
    @Value("${chat.workspace:workspace}")
    private String workspacePath;

    @Value("${harness.agent-id:hitl-chat}")
    private String harnessAgentId;

    @Value("${harness.compaction.trigger-messages:40}")
    private int compactionTriggerMessages;

    @Value("${harness.compaction.keep-messages:12}")
    private int compactionKeepMessages;

    @Value("${harness.memory.retention-days:30}")
    private int memoryRetentionDays;

    /**
     * Harness 内置工具说明：启动时用探针 Agent 采集，供前端工具列表展示
     */
    private volatile Map<String, String> harnessToolDescriptions = Map.of();

    public HarnessAgent createAgent(String modelType, String userId, String sessionId, String userMessage) {
        HarnessAgent agent = buildAgent(resolveModel(modelType), userMessage, userId);
        handleAgent(agent, userId, sessionId);
        // 历史会话的 AgentState 中保存的是旧的 default 权限模式，加载后会覆盖构建期配置，这里统一替换
        agent.setPermissionMode(userId, sessionId, PermissionMode.BYPASS);
        return agent;
    }

    /**
     * 按 HarnessAgent 要求构建运行实例。
     *
     * <p>与原项目保持一致的部分：toolkit.copy()、WorkspaceSessionStore、ToolConfirmationHook、
     * BYPASS 权限模式。Harness 新增：工作区上下文（AGENTS.md / knowledge / MEMORY.md）、
     * 长期记忆、会话压缩、skills、子代理。</p>
     */
    private HarnessAgent buildAgent(Model model, String userMessage, String creator) {
        return HarnessAgent.builder()
                //agent name是必填项，如果不存在会报错
                .name(AGENT_NAME)
                .agentId(harnessAgentId)
                // 按本轮问题命中的工具类别选择提示词；Harness 会再叠加工作区上下文
                .sysPrompt(AgentPrompts.systemPrompt(userMessage))
                //model是线程安全的，不需要每次调用createAgent方法时都创建一个新的model
                .model(model)
                //toolkit不是线程安全的，每次调用createAgent方法时，都需要使用copy()方法创建一个新的toolkit
                .toolkit(toolkitFor(creator))
                .stateStore(sessionStore())
                // 危险工具执行前挂起，等待用户确认（与原项目一致的 HITL 中间件）
                .middleware(new ToolConfirmationHook(dangerousToolStore.all()))
                .permissionContext(PERMISSION_CONTEXT)
                // 工作区：AGENTS.md、knowledge/KNOWLEDGE.md、MEMORY.md 自动进入上下文，skills 自动加载
                .workspace(Path.of(workspacePath))
                // 长期记忆：会话结束后把要点沉淀到 workspace/memory 与 MEMORY.md
                .memory(MemoryConfig.builder()
                        .model(model)
                        .sessionRetentionDays(memoryRetentionDays)
                        .build())
                // 会话压缩：消息数超阈值时保留最近对话，较早内容由模型汇总
                .compaction(CompactionConfig.builder()
                        .triggerMessages(compactionTriggerMessages)
                        .keepMessages(compactionKeepMessages)
                        .flushBeforeCompact(true)
                        .summaryPrompt(COMPACTION_SUMMARY_PROMPT)
                        .model(model)
                        .build())
                // 子代理：只允许车辆台账只读查询工具，避免子代理绕过危险工具确认
                .subagent(SubagentDeclaration.builder()
                        .name("truck-data-analyst")
                        .description("车辆台账数据查询与统计分析子代理")
                        .inlineAgentsBody("""
                                你是车辆台账数据子代理。只使用 truck_wide_get、truck_wide_search、
                                truck_wide_stats 查询真实数据；数字必须来自工具返回，禁止编造；
                                统计类问题先报总量，再按分组完整列出；明细类问题报总数并摘取关键字段。
                                """)
                        .tools(List.of("truck_wide_get", "truck_wide_search", "truck_wide_stats",
                                "get_current_time"))
                        .maxIters(12)
                        .inheritParentPermissions(true)
                        .build())
                // MCP 继续由数据库 + McpService 注册，关闭 Harness tools.json 避免重复注册
                .disableToolsConfig()
                // 不启用文件系统 / shell / web 工具：保持与原项目一致的工具面，避免绕过确认执行本机命令
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                // 会话状态仍由 WorkspaceSessionStore 统一管理，关闭 Harness 自己的会话持久化
                .disableSessionPersistence()
                .build();
    }

    /**
     * 按创建人裁剪工具集：MCP 服务与本地 API 工具只保留当前用户创建的，内置工具不受影响。
     * creator 为空（启动探针）时返回全量副本。
     */
    private Toolkit toolkitFor(String creator) {
        Toolkit scoped = toolkit.copy();
        if (!StringUtils.hasText(creator)) {
            return scoped;
        }
        Map<String, String> owners = new HashMap<>();
        for (McpServer server : mcpServerRepository.findAll()) {
            owners.put("mcp-" + server.getId(), server.getCreatedBy());
        }
        for (LocalApiToolConfig config : localApiToolRepository.findAll()) {
            owners.put(config.getName(), config.getCreatedBy());
        }
        for (String toolName : new ArrayList<>(scoped.getToolNames())) {
            AgentTool tool = scoped.getTool(toolName);
            String owner = tool instanceof McpTool mcpTool
                    ? owners.get(mcpTool.getClientName()) : owners.get(toolName);
            if (owner != null && !owner.equals(creator)) {
                scoped.removeTool(toolName);
            }
        }
        return scoped;
    }

    /**
     * 启动时构建一个探针 Agent，采集 Harness 内置工具（技能、记忆等）的名称与描述。
     * 探针只读取工具清单，不会发起模型调用或会话请求。
     */
    @PostConstruct
    void initHarnessToolCatalog() {
        try (HarnessAgent probe = buildAgent(resolveModel("DASHSCOPE"), "", null)) {
            Map<String, String> descriptions = new LinkedHashMap<>();
            for (String toolName : probe.getToolkit().getToolNames()) {
                AgentTool tool = probe.getToolkit().getTool(toolName);
                descriptions.put(toolName, tool == null ? "" : tool.getDescription());
            }
            harnessToolDescriptions = descriptions;
            log.info("Harness 工具目录初始化完成，共 {} 个工具", descriptions.size());
        } catch (Exception e) {
            log.warn("Harness 工具目录初始化失败，工具列表仅显示共享 Toolkit", e);
        }
    }

    private void handleAgent(
            HarnessAgent agent,
            String userId,
            String sessionId) {
        //会话开始时，存在流式输出的agent，将agent放到runningAgent中，可以进行中断
        runningAgent.put(agentKey(userId, sessionId), agent);
        // 会话开始时，从工作区会话记忆恢复上下文
        prepareSession(userId, sessionId);
    }

    public Flux<ChatEvent> chat(String modelType, String userId, String sessionId, String message) {
        // 仍有危险工具等待确认时，不允许直接发起新一轮对话；已产生工具结果（含拒绝的 DENIED 结果）的调用不算待确认
        if (!askingToolCalls(userId, sessionId, null).isEmpty()) {
            return Flux.just(
                    ChatEvent.error("当前会话存在待确认的危险工具调用，请先同意或拒绝后再继续对话"),
                    ChatEvent.complete());
        }
        //创建一个HarnessAgent，每次会话都创建一个新的agent，避免会话之间的状态干扰
        HarnessAgent agent = createAgent(modelType, userId, sessionId, message);

        return Flux.defer(() -> {
                    // 用 sessionId 定位会话：同一会话的多轮消息由 AgentState 自动加载与保存
                    RuntimeContext context = RuntimeContext.builder()
                            .userId(userId)
                            .sessionId(sessionId)
                            .build();
                    // 工具参数和结果都是分片下发的，按 toolCallId 累积，结束时一次性推送
                    Map<String, StringBuilder> toolArgs = new HashMap<>();
                    Map<String, StringBuilder> toolResults = new HashMap<>();
                    return handleStreamResult(agent, userId, sessionId,
                            agent.streamEvents(Msg.builder().textContent(message).build(), context),
                            toolArgs,
                            toolResults);
                   /* return agent.streamEvents(Msg.builder().textContent(message).build(), context)
                            .doFirst(() -> log.info("agent.streamEvents - 会话 {} 对话开始", sessionId))
                            .flatMap(event ->
                                    //转换event为前端接收的ChatEvent
                                    Mono.justOrEmpty(convertEventToChatEvent(event, toolArgs, toolResults)))
                            //流式输出完成后，返回完成信息，先于doFinally被调用
                            .concatWith(Flux.just(ChatEvent.complete()))
                            //流式输出结束调用此方法，将会话记忆写回工作区 workspace/{agent}/{userId}/{sessionId}/session.md
                            .doFinally(signalType -> {
                                // 会话记忆写回工作区 workspace/{agent}/{userId}/{sessionId}/session.md
                                persistSession(userId, sessionId);
                                //会话结束移除正在流式输出的agent
                                runningAgent.remove(agentKey(userId, sessionId));
                                log.info("agent.streamEvents - 会话 {} 对话结束，信号类型：{}", sessionId, signalType);
                            });*/
                })
                .doFirst(() -> log.info("Flux.defer() - 用户 {} 会话 {} 对话开始", userId, sessionId))
                //抛出异常时，调用此方法
                .doOnError(error -> log.error("Flux.defer() - 用户 {} 会话 {} 对话失败", userId, sessionId, error))
                .onErrorResume(throwable -> Flux.just(
                        //流式输出异常时，返回异常信息，包含异常信息和完成信息
                        ChatEvent.error(StringUtils.hasText(throwable.getMessage())
                                ? throwable.getMessage()
                                : throwable.getClass().getSimpleName()),
                        ChatEvent.complete()))
                .doFinally(signalType ->
                        log.info("Flux.defer() - 用户 {} 会话 {} 对话结束，信号类型：{}", userId, sessionId, signalType));
    }

    /**
     * 处理流式事件结果，将事件转换为前端接收的ChatEvent
     *
     * @param agent       会话agent
     * @param userId      用户标识
     * @param sessionId   会话标识
     * @param eventFlux   事件流
     * @param toolArgs    工具参数
     * @param toolResults 工具结果
     * @return 前端接收的ChatEvent流
     */
    private Flux<ChatEvent> handleStreamResult(
            HarnessAgent agent,
            String userId,
            String sessionId,
            Flux<AgentEvent> eventFlux,
            Map<String, StringBuilder> toolArgs,
            Map<String, StringBuilder> toolResults) {
        // 命中危险工具时会挂起等待确认，此时不能移除 agent
        //true表示需要需要保留agent，false表示可以移除agent
        AtomicBoolean awaitingConfirm = new AtomicBoolean(false);
        // 中间件产生的 RequireUserConfirmEvent 不会进入 streamEvents 的事件汇，需流结束后兜底补发
        // 确认事件（来自前端）不会重复进入此 Flux，true 表示已补发事件信息,无须再补发；false表示未补发事件信息
        AtomicBoolean confirmSent = new AtomicBoolean(false);
        return eventFlux.doFirst(() -> log.info("agent.streamEvents - 用户 {} 会话 {} 对话开始", userId, sessionId))
                .flatMap(event ->
                        //转换event为前端接收的ChatEvent
                        Mono.justOrEmpty(convertEventToChatEvent(
                                event, toolArgs, toolResults, awaitingConfirm, confirmSent)))
                // 中间件的确认事件不在事件流中，流结束时从 AgentState 兜底补发 TOOL_CONFIRM
                .concatWith(Flux.defer(() -> {
                    if (confirmSent.get()) {
                        return Flux.<ChatEvent>empty();
                    }
                    //获取需要确认且没有调用结果的列表
                    List<Map<String, Object>> pending = pendingConfirmations(userId, sessionId);
                    if (pending.isEmpty()) {
                        return Flux.<ChatEvent>empty();
                    }
                    //如果没有补发事件信息，且在state中查到存在待确认、无调用结果的工具调用，则补发事件信息，将confirmSent设为true；
                    // 同时将保留agent，将awaitingConfirm设为true
                    awaitingConfirm.set(true);
                    confirmSent.set(true);
                    log.info("用户 {} 会话 {} 危险工具待确认，补发 TOOL_CONFIRM：{}", userId, sessionId,
                            pending.stream().map(item -> item.get("toolName")).toList());
                    return Flux.just(ChatEvent.toolConfirm(pending).withSource("AgentState"));
                }))
                //流式输出完成后，返回完成信息，先于doFinally被调用
                .concatWith(Flux.just(ChatEvent.complete()))
                //流式输出结束调用此方法，将会话记忆写回工作区 workspace/{agent}/{userId}/{sessionId}/session.md
                .doFinally(signalType -> {
                    // 会话记忆写回工作区 workspace/{agent}/{userId}/{sessionId}/session.md
                    persistSession(userId, sessionId);
                    if (awaitingConfirm.get()) {
                        log.info("用户 {} 会话 {} 等待危险工具确认，保留运行中的 agent", userId, sessionId);
                        return;
                    }
                    //会话结束移除正在流式输出的agent
                    runningAgent.remove(agentKey(userId, sessionId));
                    log.info("agent.streamEvents - 用户 {} 会话 {} 对话结束，信号类型：{}", userId, sessionId, signalType);
                });
    }
    /**
     * 工作区文件存储的 AgentState，用于读写会话上下文。
     */
    private AgentStateStore sessionStore() {
        return workspaceSessionStore.agentStateStore(AGENT_NAME);
    }

    private Model resolveModel(String modelType) {
        return switch (modelType) {
            case "LOCAL" -> ollamaChatModel;
            case "DASHSCOPE" -> dashScopeChatModel;
            case "OPENAI" -> openAIChatModel;
            default -> throw new IllegalArgumentException("Unknown model type: " + modelType);
        };
    }

    /**
     * 将 AgentScope 的单个事件转换为前端使用的 ChatEvent，无事可发时返回 null。
     * @param event AgentScope 事件
     * @param toolArgs 工具参数，用于累积工具参数增量，工具调用结束时统一推送，由大模型生成并推送至agent
     * @param toolResults 工具结果，用于累积工具结果增量，工具结果结束时统一推送，toolResults由本地方法生成，
     *                    并将toolResults发送至大模型，大模型分析推理后返回结果至前端输出
     * @param awaitingConfirm 是否等待确认，用于判断是否需要保留agent
     * @param confirmSent 是否已补发确认事件，用于判断是否需要补发确认事件
     */
    private ChatEvent convertEventToChatEvent(AgentEvent event,
                                              Map<String, StringBuilder> toolArgs,
                                              Map<String, StringBuilder> toolResults,
                                              AtomicBoolean awaitingConfirm,
                                              AtomicBoolean confirmSent) {
        return switch (event) {
            // 正文增量：逐段推送，incremental=true
            case TextBlockDeltaEvent e when StringUtils.hasText(e.getDelta()) ->
                    ChatEvent.text(e.getDelta(), true).withSource(e.getClass().getSimpleName());
            // 工具参数增量：先累积，等调用结束时统一推送
            case ToolCallDeltaEvent e -> {
                toolArgs.computeIfAbsent(e.getToolCallId(), key -> new StringBuilder()).append(e.getDelta());
                yield null;
            }
            // 工具调用结束：推送工具名、id 和完整参数
            case ToolCallEndEvent e -> {
                StringBuilder args = toolArgs.remove(e.getToolCallId());
                //yield 语句：返回一个值并退出当前的 switch 表达式
                yield ChatEvent.toolUse(e.getToolCallId(), e.getToolCallName(),
                                parseToolInput(args == null ? null : args.toString()))
                        .withSource(e.getClass().getSimpleName());
            }
            // 工具结果增量：先累积，等结果结束时统一推送
            case ToolResultTextDeltaEvent e -> {
                toolResults.computeIfAbsent(e.getToolCallId(), key -> new StringBuilder()).append(e.getDelta());
                yield null;
            }
            // 工具结果结束：推送完整结果，并记录 MCP / 本地 API 的最近执行情况
            case ToolResultEndEvent e -> {
                StringBuilder result = toolResults.remove(e.getToolCallId());
                String content = result == null ? "" : result.toString();
                // 部分工具把失败包装成正常文本返回（框架状态仍是 SUCCESS），按内容修正状态
                ToolResultState state = e.getState();
                if (reportsFailure(content) && state != ToolResultState.ERROR) {
                    state = ToolResultState.ERROR;
                }
                toolUsageRecorder.record(e.getToolCallName(), state, content);
                yield ChatEvent.toolResult(e.getToolCallId(), e.getToolCallName(),
                                content,
                                state == null ? null : state.name())
                        .withSource(e.getClass().getSimpleName());
            }
            // 最终结果：完整文本，incremental=false（等价旧 API 的 !event.isLast()）
            case AgentResultEvent e -> {
                // 兜底：结果因等待危险工具确认而暂停时，同样保留运行中的 agent
                if (e.getResult() != null
                        && e.getResult().getGenerateReason() == GenerateReason.PERMISSION_ASKING) {
                    awaitingConfirm.set(true);
                }
                String content = Optional.ofNullable(e.getResult().getContentBlocks(TextBlock.class))
                        .stream()
                        .filter(v -> !v.isEmpty())
                        .flatMap(List::stream)
                        .map(TextBlock::getText)
                        .collect(Collectors.joining());
                yield StringUtils.hasText(content)
                        ? ChatEvent.text(content, false).withSource(e.getClass().getSimpleName())
                        : null;
            }
            // 危险工具待确认：挂起标记 + 推送待确认工具调用
            case RequireUserConfirmEvent e -> {
                awaitingConfirm.set(true);
                confirmSent.set(true);
                List<Map<String, Object>> pending = e.getToolCalls().stream()
                        .map(call -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("toolId", call.getId());
                            item.put("toolName", call.getName());
                            item.put("toolInput", call.getInput() == null ? Map.of() : call.getInput());
                            item.put("dangerous", true);
                            return item;
                        })
                        .toList();
                yield ChatEvent.toolConfirm(pending).withSource(e.getClass().getSimpleName());
            }
            // 运行被停止（确认时由中间件触发），前端以 complete 收尾，无需额外事件
            case RequestStopEvent e -> null;
            default -> null;
        };
    }

    /**
     * 工具参数是 JSON 字符串，解析失败时把原文放进 raw 字段，避免丢信息。
     */
    private Map<String, Object> parseToolInput(String json) {
        if (!StringUtils.hasText(json)) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ignored) {
            return Map.of("raw", json);
        }
    }

    /**
     * 会话开始时准备上下文：内存中不存在该会话时，从工作区 Markdown 会话记忆恢复；
     * 工作区也没有记录则新建空会话。
     *
     * @param sessionId 会话标识
     */
    private void prepareSession(String userId, String sessionId) {
        if (sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class).isPresent()) {
            return;
        }
        List<Msg> context = workspaceSessionStore.readSession(AGENT_NAME, userId, sessionId).stream()
                .map(message -> {
                    boolean user = "user".equals(message.get("role"));
                    Msg.Builder builder = Msg.builder()
                            .role(user ? MsgRole.USER : MsgRole.ASSISTANT)
                            .textContent(message.get("text"));
                    // 恢复原消息时间：用户取发起时间，助手取完成时间，保证再次落盘时时间不变；
                    // 旧消息没有时间时显式置空，避免被恢复时刻覆盖成假时间
                    String timestamp = user ? message.get("startedAt") : message.get("finishedAt");
                    if (!StringUtils.hasText(timestamp)) {
                        timestamp = message.get("startedAt");
                    }
                    builder.timestamp(StringUtils.hasText(timestamp) ? timestamp : "");
                    return builder.build();
                })
                .toList();
        sessionStore().save(userId, sessionId, STATE_KEY,
                AgentState.builder()
                        .userId(userId)
                        .sessionId(sessionId)
                        .context(new ArrayList<>(context))
                        .build());
        if (!context.isEmpty()) {
            log.info("会话 {} 已从工作区恢复 {} 条历史消息", sessionId, context.size());
        }
    }

    /**
     * 将当前会话记忆写入工作区 session.md。
     * @param userId    用户标识
     * @param sessionId 会话标识
     */
    private void persistSession(String userId, String sessionId) {
        List<Map<String, String>> history = historyFromState(userId, sessionId);
        if (history.isEmpty()) {
            return;
        }
        workspaceSessionStore.saveSession(AGENT_NAME, userId, sessionId, history,
                System.currentTimeMillis());
    }

    /*private String resolveUserId(String userId) {
        return StringUtils.hasText(userId) ? userId : DEFAULT_USER_ID;
    }*/

    /**
     * 删除单个会话：内存会话与工作区 session.md 同步删除。
     * @param userId 用户 ID
     * @param sessionId 会话 ID
     * @return 是否真的删除了会话
     */
    public boolean deleteSession(String userId, String sessionId) {
        String uid = userId;
        if (!StringUtils.hasText(sessionId)) {
            return false;
        }
        boolean deleted = false;
        if (sessionStore().exists(uid, sessionId)) {
            sessionStore().delete(uid, sessionId);
            deleted = true;
        }
        if (workspaceSessionStore.deleteSession(AGENT_NAME, uid, sessionId)) {
            deleted = true;
        }
        return deleted;
    }

    /**
     * 清空指定用户的全部会话，内存与工作区同步清理。
     * @param userId 用户 ID
     * @return 删除的会话数量
     */
    public int clearSessions(String userId) {
        String uid = userId;
        Set<String> sessionIds = new HashSet<>(sessionStore().listSessionIds(uid));
        sessionIds.addAll(workspaceSessionStore.listSessionIds(AGENT_NAME, uid));
        sessionIds.forEach(id -> sessionStore().delete(uid, id));
        workspaceSessionStore.clearUserSessions(AGENT_NAME, uid);
        return sessionIds.size();
    }

    /**
     * 列出指定用户的全部会话，按最近活跃时间倒序；标题取首条用户消息。
     * @param userId 用户 ID
     */
    public List<Map<String, Object>> getSessionList(String userId) {
        String uid = userId;
        Set<String> sessionIds = new LinkedHashSet<>(workspaceSessionStore.listSessionIds(AGENT_NAME, uid));
        // Harness 状态存储会把含中文等字符的会话 ID 编码成 Base64URL 目录，
        // 这里还原成可读 ID 并与 session.md 的目录去重，避免同一任务会话出现两次
        for (String storedId : sessionStore().listSessionIds(uid)) {
            String readableId = decodeStateSessionId(storedId);
            String sessionId = readableId != null ? readableId : storedId;
            if (sessionIds.contains(storedId) || sessionIds.contains(sessionId)) {
                continue;
            }
            sessionIds.add(sessionId);
        }
        return sessionIds.stream()
                .map(id -> {
                    // 列表只取标题与条数，不触发历史时间回填
                    List<Map<String, String>> history =
                            workspaceSessionStore.readSession(AGENT_NAME, uid, id);
                    if (history.isEmpty()) {
                        history = historyFromState(uid, id);
                    }
                    String title = history.stream()
                            .filter(item -> "user".equals(item.get("role")))
                            .map(item -> item.get("text"))
                            .findFirst()
                            .orElse("新对话");
                    if (title.length() > 16) {
                        title = title.substring(0, 16);
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("sessionId", id);
                    item.put("title", title);
                    item.put("messages", history.size());
                    item.put("updatedAt",
                            workspaceSessionStore.lastModifiedMillis(AGENT_NAME, uid, id));
                    return item;
                })
                .sorted(Comparator.comparingLong((Map<String, Object> item) -> (Long) item.get("updatedAt")).reversed())
                .toList();
    }

    /**
     * 还原 Harness 状态存储的 Base64URL 会话 ID；UUID 等原样 ID 返回 null。
     */
    private static String decodeStateSessionId(String storedId) {
        if (!StringUtils.hasText(storedId) || storedId.contains("-") && storedId.length() == 36) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(storedId), StandardCharsets.UTF_8);
            if (decoded.equals(storedId) || decoded.isBlank()) {
                return null;
            }
            boolean printable = decoded.chars()
                    .allMatch(c -> c >= 0x20 && c != 0xFFFD);
            if (!printable) {
                return null;
            }
            // 只看能还原成任务会话或含非 ASCII 的可读名称，避免误判普通 ASCII ID
            boolean readable = decoded.startsWith("task-") || decoded.chars().anyMatch(c -> c > 0x7F);
            return readable ? decoded : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 查询会话记忆：优先使用 Harness 上下文，缺失时回退到工作区 session.md。
     * 展示历史不做应用层压缩，压缩完全由 Harness 的上下文压缩决定。
     * @param userId 用户 ID
     * @param sessionId 会话 ID
     */
    public List<Map<String, String>> getSessionHistory(String userId, String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return List.of();
        }
        List<Map<String, String>> history;
        if (sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class).isPresent()) {
            history = historyFromState(userId, sessionId);
        } else {
            history = workspaceSessionStore.readSession(AGENT_NAME, userId, sessionId);
            if (!history.isEmpty()) {
                history = backfillHistoryTimes(userId, sessionId, history);
            }
        }
        // 压缩摘要消息只展示概要正文，隐藏 Harness 生成的英文说明与 <summary> 标签
        for (Map<String, String> item : history) {
            item.put("text", displaySessionText(item.get("text")));
        }
        return history;
    }

    /**
     * 展示历史压缩：未达到 trigger-messages 时持续累积；
     * 达到阈值后只保留最新压缩摘要与最近 keep-messages 条消息。
     */
    private List<Map<String, String>> compactDisplayHistory(List<Map<String, String>> history,
                                                            String userId, String sessionId) {
        Map<String, String> storedSummary = null;
        List<Map<String, String>> messages = new ArrayList<>();
        for (Map<String, String> item : history) {
            if (!isCompactionSummary(item.get("text"))) {
                messages.add(item);
                continue;
            }
            if (storedSummary == null) {
                storedSummary = item;
            }
        }
        if (messages.size() < Math.max(1, compactionTriggerMessages)) {
            return withSummary(storedSummary, messages);
        }
        Map<String, String> latestSummary = latestCompactionSummary(userId, sessionId);
        int keep = Math.max(0, Math.min(compactionKeepMessages, messages.size()));
        return withSummary(latestSummary != null ? latestSummary : storedSummary,
                new ArrayList<>(messages.subList(messages.size() - keep, messages.size())));
    }

    private static List<Map<String, String>> withSummary(Map<String, String> summary,
                                                         List<Map<String, String>> messages) {
        if (summary == null) {
            return messages;
        }
        List<Map<String, String>> history = new ArrayList<>(messages.size() + 1);
        history.add(summary);
        history.addAll(messages);
        return history;
    }

    /**
     * 状态中最新的压缩摘要，用于展示层压缩时的摘要内容。
     */
    private Map<String, String> latestCompactionSummary(String userId, String sessionId) {
        Msg latest = null;
        for (Msg msg : sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class)
                .map(AgentState::getContext)
                .orElse(List.of())) {
            if (msg.getRole() != MsgRole.USER || !isCompactionSummary(msg.getTextContent())) {
                continue;
            }
            if (latest == null || compareMessageTime(msg, latest) >= 0) {
                latest = msg;
            }
        }
        if (latest == null) {
            return null;
        }
        Map<String, String> summary = new LinkedHashMap<>();
        summary.put("role", "user");
        summary.put("text", displaySessionText(latest.getTextContent()));
        if (StringUtils.hasText(latest.getTimestamp())) {
            summary.put("startedAt", latest.getTimestamp());
        }
        return summary;
    }

    private static int compareMessageTime(Msg left, Msg right) {
        String leftTime = StringUtils.hasText(left.getTimestamp()) ? left.getTimestamp() : "";
        String rightTime = StringUtils.hasText(right.getTimestamp()) ? right.getTimestamp() : "";
        return leftTime.compareTo(rightTime);
    }

    private static boolean isCompactionSummary(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.strip();
        return trimmed.startsWith("You are in the middle of a conversation that has been summarized")
                // 展示端已去掉英文包装的中文摘要
                || trimmed.startsWith("## 用户目标");
    }

    /**
     * 去掉 Harness 压缩摘要消息的英文包装与 &lt;summary&gt; 标签，仅保留摘要正文。
     */
    private static String displaySessionText(String text) {
        if (!isCompactionSummary(text)) {
            return text;
        }
        String trimmed = text.strip();
        int start = trimmed.indexOf("<summary>");
        int end = trimmed.lastIndexOf("</summary>");
        if (start >= 0 && end > start) {
            return trimmed.substring(start + "<summary>".length(), end).strip();
        }
        return trimmed;
    }

    /**
     * 旧版会话记忆没有时间标题：按 Harness 事件流（sessions/{id}.jsonl）回填近似时间并写回 session.md。
     *
     * <p>事件流只在消息批次级别记录时间，回填结果按批次时间对齐，仅用于展示历史气泡时间。</p>
     */
    private List<Map<String, String>> backfillHistoryTimes(String userId, String sessionId,
                                                           List<Map<String, String>> history) {
        boolean missing = history.stream()
                .anyMatch(item -> !StringUtils.hasText(item.get("startedAt")));
        if (!missing) {
            return history;
        }
        List<Map<String, String>> transcript =
                workspaceSessionStore.readTranscriptMessages(AGENT_NAME, userId, sessionId);
        if (transcript.isEmpty()) {
            return history;
        }
        boolean changed = false;
        int cursor = 0;
        String previous = null;
        for (Map<String, String> message : history) {
            if (StringUtils.hasText(message.get("startedAt"))) {
                previous = message.get("finishedAt");
                if (!StringUtils.hasText(previous)) {
                    previous = message.get("startedAt");
                }
                continue;
            }
            String role = message.get("role");
            String text = normalizeHistoryText(message.get("text"));
            // 从游标之后找到第一条同角色同内容的事件；找不到时游标不前进，
            // 避免会话记忆里的压缩摘要等无对应事件的消息吞掉后续匹配机会
            int found = -1;
            for (int i = cursor; i < transcript.size(); i++) {
                Map<String, String> event = transcript.get(i);
                if (role.equals(event.get("role"))
                        && text.equals(normalizeHistoryText(event.get("text")))) {
                    found = i;
                    break;
                }
            }
            if (found < 0) {
                continue;
            }
            Map<String, String> event = transcript.get(found);
            cursor = found + 1;
            String time = formatSessionTime(Long.parseLong(event.get("timestamp")));
            if ("user".equals(role)) {
                message.put("startedAt", time);
            } else {
                message.put("startedAt", previous != null ? previous : time);
                message.put("finishedAt", time);
            }
            previous = time;
            changed = true;
        }
        if (changed) {
            workspaceSessionStore.saveSession(AGENT_NAME, userId, sessionId, history, System.currentTimeMillis());
        }
        return history;
    }

    private static String normalizeHistoryText(String text) {
        return text == null ? "" : text.replaceAll("\\s+", "");
    }

    /**
     * 从内存会话状态中提取用户与助手的文本消息。
     * @param userId 用户 ID
     * @param sessionId 会话 ID
     */
    private List<Map<String, String>> historyFromState(String userId, String sessionId) {
        List<Msg> messages = new ArrayList<>();
        Msg summary = null;
        for (Msg msg : sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class)
                .map(AgentState::getContext)
                .orElse(List.of())) {
            if (msg.getRole() != MsgRole.USER && msg.getRole() != MsgRole.ASSISTANT) {
                continue;
            }
            if (!StringUtils.hasText(msg.getTextContent())) {
                continue;
            }
            if (isCompactionSummary(msg.getTextContent())) {
                if (summary == null || compareMessageTime(msg, summary) >= 0) {
                    summary = msg;
                }
                continue;
            }
            messages.add(msg);
        }
        // 压缩后状态里的消息不再按时间排列，先按时间恢复对话顺序
        messages.sort(Comparator.comparing(msg -> StringUtils.hasText(msg.getTimestamp()) ? msg.getTimestamp() : ""));
        List<Map<String, String>> history = new ArrayList<>();
        if (summary != null) {
            // Harness 压缩摘要固定展示在历史最前面
            Map<String, String> item = new LinkedHashMap<>();
            item.put("role", "user");
            item.put("text", displaySessionText(summary.getTextContent()));
            if (StringUtils.hasText(summary.getTimestamp())) {
                item.put("startedAt", summary.getTimestamp());
            }
            history.add(item);
        }
        String previousTime = null;
        for (Msg msg : messages) {
            boolean user = msg.getRole() == MsgRole.USER;
            String time = StringUtils.hasText(msg.getTimestamp()) ? msg.getTimestamp() : null;
            Map<String, String> item = new LinkedHashMap<>();
            item.put("role", user ? "user" : "assistant");
            item.put("text", msg.getTextContent());
            if (time != null) {
                // 助手消息创建于生成结束时，作为完成时间；发起时间取上一条消息时间
                if (user) {
                    item.put("startedAt", time);
                } else {
                    item.put("startedAt", previousTime != null ? previousTime : time);
                    item.put("finishedAt", time);
                }
                previousTime = time;
            }
            history.add(item);
        }
        return history;
    }

    /**
     * 会话记忆中的时间格式，与 Msg 时间戳保持一致。
     */
    private static String formatSessionTime(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"));
    }

    /**
     * 可用工具列表：名称、描述以及是否为危险工具，供前端展示与标识。
     *
     * <p>包含两部分：共享 Toolkit 中的业务/MCP 工具，以及 Harness 注入的内置工具
     * （skills、memory 等）。后者由启动时的探针 Agent 采集。</p>
     */
    public List<Map<String, Object>> getToolNames() {
        Map<String, String> tools = new LinkedHashMap<>(harnessToolDescriptions);
        Toolkit scoped = toolkitFor(UserContext.get());
        for (String toolName : scoped.getToolNames()) {
            AgentTool tool = scoped.getTool(toolName);
            if (tool != null) {
                tools.put(toolName, tool.getDescription());
            }
        }
        List<Map<String, Object>> toolInfo = new ArrayList<>();
        tools.forEach((toolName, description) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", toolName);
            item.put("description", description);
            // 共享 Toolkit 中的工具视为业务工具；仅由 Harness 注入的视为内置工具
            item.put("sourceType", toolkit.getTool(toolName) != null ? "business" : "builtin");
            item.put("dangerous", dangerousToolStore.isDangerous(toolName));
            toolInfo.add(item);
        });
        return toolInfo;
    }

    /**
     * 勾选/取消勾选危险工具并持久化；未知工具返回 false。
     * @param toolName    工具名称
     * @param dangerous   是否危险
     */
    public boolean setDangerousTool(String toolName, boolean dangerous) {
        boolean known = toolkit.getTool(toolName) != null
                || harnessToolDescriptions.containsKey(toolName);
        if (!StringUtils.hasText(toolName) || !known) {
            return false;
        }
        dangerousToolStore.setDangerous(toolName, dangerous);
        return true;
    }

    /**
     * 判断工具是否可用于定时任务。
     *
     * <p>仅共享 Toolkit 中的 MCP、本地 API 与业务工具可被调度；记忆、会话、技能、
     * 子代理等内容类内置工具依赖当前对话上下文，不参与定时任务。</p>
     */
    public boolean isSchedulableTool(String toolName) {
        return StringUtils.hasText(toolName)
                && toolkit.getTool(toolName) != null
                && !dangerousToolStore.isDangerous(toolName);
    }

    /**
     * 定时任务可选的工具清单，按 MCP / 本地 API / 业务工具分类，供前端分组展示。
     */
    public List<Map<String, Object>> getSchedulableTools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        Toolkit scoped = toolkitFor(UserContext.get());
        for (String toolName : scoped.getToolNames()) {
            AgentTool tool = scoped.getTool(toolName);
            if (tool == null || dangerousToolStore.isDangerous(toolName)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", toolName);
            item.put("description", tool.getDescription());
            item.put("sourceType", sourceTypeOf(tool));
            tools.add(item);
        }
        tools.sort(Comparator.comparing(item -> String.valueOf(item.get("name"))));
        return tools;
    }

    private String sourceTypeOf(AgentTool tool) {
        if (tool instanceof McpTool) {
            return "mcp";
        }
        if (tool instanceof HttpApiTool) {
            return "localApi";
        }
        return "business";
    }

    /**
     * 直接调用共享 Toolkit 中的工具，用于参数已明确的定时任务。
     *
     * <p>仅支持通过 MCP 或内置注册进入共享 Toolkit 的工具；Harness 内置工具
     * 没有独立的调用入口，应清空参数交给 {@link #runAgentTask} 执行。</p>
     *
     * @param toolName 工具名称
     * @param input    工具入参
     * @return 工具返回的文本结果
     */
    public String callToolDirectly(String toolName, Map<String, Object> input) {
        if (!StringUtils.hasText(toolName) || toolkit.getTool(toolName) == null) {
            throw new IllegalArgumentException("工具 " + toolName + " 不支持直接调用，请清空参数由 Agent 执行");
        }
        Map<String, Object> arguments = input == null ? Map.of() : input;
        String content;
        try {
            content = OBJECT_MAPPER.writeValueAsString(arguments);
        } catch (Exception e) {
            throw new IllegalArgumentException("工具参数无法序列化：" + e.getMessage(), e);
        }
        ToolUseBlock toolUse = ToolUseBlock.builder()
                .id(UUID.randomUUID().toString())
                .name(toolName)
                .input(arguments)
                .content(content)
                .build();
        ToolResultBlock result = toolkit.callTool(ToolCallParam.builder()
                        .toolUseBlock(toolUse)
                        .input(arguments)
                        .build())
                .block(Duration.ofMinutes(2));
        if (result == null) {
            throw new IllegalStateException("工具 " + toolName + " 未返回结果");
        }
        String text = textOf(result.getOutput());
        ToolResultState state = result.getState();
        toolUsageRecorder.record(toolName, state, text);
        // 宽表工具会把鉴权失败包装成正常文本返回，按内容一并识别
        if (state == ToolResultState.ERROR
                || state == ToolResultState.DENIED
                || state == ToolResultState.INTERRUPTED
                || reportsFailure(text)) {
            throw new IllegalStateException("工具 " + toolName + " 执行失败：" + text);
        }
        return text;
    }

    /**
     * 用 Agent 执行定时任务：直接在任务会话中运行，历史与压缩完全交给 Harness。
     *
     * <p>用户维度的会话记忆（agent_state、session.md、Harness 长期记忆）都按 userId 隔离，
     * 因此任务会话必须挂在创建用户名下，避免多用户的任务记忆互相串用。</p>
     *
     * @param taskId   任务主键
     * @param userId   任务归属用户，即结果推送用户；为空时归入调度专用用户
     * @param taskName 任务名称
     * @param purpose  用途说明，作为任务目标交给 Agent
     * @param params   任务参数 JSON，可为空
     * @return Agent 输出的文本结果
     */
    public String runAgentTask(long taskId, String userId, String taskName, String purpose, String params) {
        String taskUserId = StringUtils.hasText(userId) ? userId.trim() : SCHEDULER_USER_ID;
        String taskSessionId = taskSessionId(taskId, taskName);
        StringBuilder prompt = new StringBuilder("【定时任务】：").append(taskName);
        if (StringUtils.hasText(purpose)) {
            prompt.append("\n任务目标：").append(purpose);
        }
        if (StringUtils.hasText(params)) {
            prompt.append("\n任务参数：").append(params);
        }
        prompt.append("\n请按任务目标完成执行，并直接输出可推送给用户的最终结果。");

        HarnessAgent agent = createAgent("DASHSCOPE", taskUserId, taskSessionId, prompt.toString());
        try {
            RuntimeContext context = RuntimeContext.builder()
                    .userId(taskUserId)
                    .sessionId(taskSessionId)
                    .build();
            List<AgentEvent> events = agent.streamEvents(
                            Msg.builder().textContent(prompt.toString()).build(), context)
                    .collectList()
                    .block(Duration.ofMinutes(5));
            if (events == null) {
                throw new IllegalStateException("Agent 未返回结果");
            }
            Msg result = null;
            Map<String, StringBuilder> toolResults = new HashMap<>();
            Map<String, ToolOutcome> outcomes = new LinkedHashMap<>();
            for (AgentEvent event : events) {
                if (event instanceof ToolResultTextDeltaEvent delta) {
                    toolResults.computeIfAbsent(delta.getToolCallId(), key -> new StringBuilder())
                            .append(delta.getDelta());
                } else if (event instanceof ToolResultEndEvent end) {
                    StringBuilder buffer = toolResults.remove(end.getToolCallId());
                    outcomes.put(end.getToolCallId(), new ToolOutcome(end.getToolCallName(),
                            end.getState(), buffer == null ? "" : buffer.toString()));
                } else if (event instanceof AgentResultEvent agentResult) {
                    result = agentResult.getResult();
                }
            }
            // 工具输出内容不一定随事件下发，改用 Agent 状态中的工具结果补齐输出与状态
            AgentState state = agent.getAgentState();
            if (state != null && state.getContext() != null) {
                for (Msg message : state.getContext()) {
                    if (message.getContent() == null) {
                        continue;
                    }
                    for (ContentBlock block : message.getContent()) {
                        if (!(block instanceof ToolResultBlock toolResult)
                                || !outcomes.containsKey(toolResult.getId())) {
                            continue;
                        }
                        ToolOutcome previous = outcomes.get(toolResult.getId());
                        String content = textOf(toolResult.getOutput());
                        outcomes.put(toolResult.getId(), new ToolOutcome(
                                StringUtils.hasText(toolResult.getName())
                                        ? toolResult.getName() : previous.name(),
                                toolResult.getState() == null ? previous.state() : toolResult.getState(),
                                StringUtils.hasText(content) ? content : previous.content()));
                    }
                }
            }
            int succeededTools = 0;
            String toolFailure = null;
            for (ToolOutcome outcome : outcomes.values()) {
                // 业务工具（如车辆宽表）会把鉴权失败包装成正常文本返回，需同时按内容识别
                boolean failed = outcome.state() == ToolResultState.ERROR
                        || outcome.state() == ToolResultState.DENIED
                        || outcome.state() == ToolResultState.INTERRUPTED
                        || reportsFailure(outcome.content());
                if (failed) {
                    if (toolFailure == null) {
                        toolFailure = "工具 " + outcome.name() + " 执行失败："
                                + (outcome.content().isEmpty() ? "未返回错误详情" : outcome.content());
                    }
                } else if (!AUXILIARY_TOOLS.contains(outcome.name())) {
                    succeededTools++;
                }
            }
            String text = textOf(result);
            if (!StringUtils.hasText(text)) {
                throw new IllegalStateException("Agent 未返回结果");
            }
            // 所有工具调用都失败时，模型只会输出一段失败说明；按任务失败处理，交由调度器重试
            if (succeededTools == 0 && toolFailure != null) {
                throw new IllegalStateException(toolFailure + "（" + text + "）");
            }
            // 模型未成功调用任何工具却回报鉴权失败：说明它沿用了历史结论，同样按失败处理
            if (succeededTools == 0 && reportsAuthFailure(text)) {
                throw new IllegalStateException(text);
            }
            persistSession(taskUserId, taskSessionId);
            return text;
        } finally {
            runningAgent.remove(agentKey(taskUserId, taskSessionId));
        }
    }

    /**
     * 识别被工具包装成正常文本的失败结果：车辆宽表统一以“查询失败：”开头，
     * 鉴权失败也会原样出现在文本中。
     */
    private static boolean reportsFailure(String content) {
        if (!StringUtils.hasText(content)) {
            return false;
        }
        String text = content.trim();
        // 工具结果可能是被 JSON 序列化的字符串（首尾带引号），先还原为原始文本
        if (text.startsWith("\"")) {
            try {
                var node = OBJECT_MAPPER.readTree(text);
                if (node != null && node.isTextual()) {
                    text = node.asText().trim();
                }
            } catch (Exception ignored) {
                // 保留原文继续按前缀判断
            }
        }
        if (isFailureText(text)) {
            return true;
        }
        // 部分接口以 HTTP 200 返回业务错误码，例如 {"code":401,"msg":"后端返回空响应"}
        if (text.startsWith("{")) {
            try {
                var node = OBJECT_MAPPER.readTree(text);
                var code = node.get("code");
                if (code != null && code.isNumber()) {
                    int value = code.asInt();
                    if (value != 0 && value != 200) {
                        return true;
                    }
                }
                var success = node.get("success");
                if (success != null && success.isBoolean() && !success.asBoolean()) {
                    return true;
                }
            } catch (Exception ignored) {
                // 无法解析为 JSON 时按正常结果处理
            }
        }
        return false;
    }

    /**
     * 工具失败文本前缀：各工具把调用失败包装成正常返回值时统一使用这些前缀，
     * 前端 chat-api.js 的 toolResultFailed 使用同一套规则。
     */
    private static final List<String> FAILURE_PREFIXES = List.of(
            "查询失败：",
            "定位参数缺失：",
            "本地 API 调用失败：",
            "本地 API 返回 HTTP ",
            "本地系统接口调用失败：",
            "参数错误：",
            "参数 keyword 不能为空");

    private static boolean isFailureText(String text) {
        if (!StringUtils.hasText(text)) {
            return false;
        }
        for (String prefix : FAILURE_PREFIXES) {
            if (text.startsWith(prefix)) {
                return true;
            }
        }
        return text.contains("Token 未配置或已过期");
    }

    /**
     * 识别模型最终回复中的鉴权失败说明。
     */
    private static boolean reportsAuthFailure(String text) {
        return text.contains("Token 未配置或已过期")
                || (text.contains("鉴权") && text.contains("失败"));
    }

    /**
     * 单次工具调用的结果：名称、状态与输出文本。
     */
    private record ToolOutcome(String name, ToolResultState state, String content) {
    }

    /**
     * 任务对应的会话 ID，供调度器推送结果时复用同一个会话。
     */
    public String taskSessionIdFor(long taskId, String taskName) {
        return taskSessionId(taskId, taskName);
    }

    /**
     * 定时任务会话 ID：task-<主键>-<任务名>，便于在会话目录中直接识别对应任务。
     *
     * <p>任务名中的空白与文件系统非法字符替换为 -，并限制长度，避免路径过长。</p>
     */
    private static String taskSessionId(long taskId, String taskName) {
        String name = StringUtils.hasText(taskName) ? taskName.trim() : "";
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}\\s]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^[-_]+|[-_]+$", "");
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        return name.isEmpty() ? "task-" + taskId : "task-" + taskId + "-" + name;
    }

    /**
     * 把定时任务结果追加到用户的会话记忆，供前端历史列表与打开会话时展示。
     *
     * <p>目标会话正在对话时跳过写入，避免覆盖运行中的会话上下文。</p>
     *
     * @return 是否写入成功
     */
    public boolean appendTaskResult(String userId,
                                    String sessionId,
                                    String taskName,
                                    String purpose,
                                    String result) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(sessionId) || !StringUtils.hasText(result)) {
            return false;
        }
        if (runningAgent.containsKey(agentKey(userId, sessionId))) {
            return false;
        }
        String header = "【定时任务】" + taskName
                + (StringUtils.hasText(purpose) ? "\n" + purpose : "");
        String content = "【定时任务结果】" + taskName + "\n" + result;
        Optional<AgentState> stateOptional = sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class);
        List<Map<String, String>> history = new ArrayList<>();
        if (stateOptional.isPresent()) {
            history.addAll(historyFromState(userId, sessionId));
        }
        if (history.isEmpty()) {
            history.addAll(workspaceSessionStore.readSession(AGENT_NAME, userId, sessionId));
        }
        String pushedAt = formatSessionTime(System.currentTimeMillis());
        Map<String, String> pushed = new LinkedHashMap<>();
        pushed.put("role", "user");
        pushed.put("text", header);
        pushed.put("startedAt", pushedAt);
        pushed.put("finishedAt", pushedAt);
        Map<String, String> answer = new LinkedHashMap<>();
        answer.put("role", "assistant");
        answer.put("text", content);
        answer.put("startedAt", pushedAt);
        answer.put("finishedAt", pushedAt);
        history.add(pushed);
        history.add(answer);
        history = compactDisplayHistory(history, userId, sessionId);
        workspaceSessionStore.saveSession(AGENT_NAME, userId, sessionId, history, System.currentTimeMillis());
        stateOptional.ifPresent(state -> {
            state.contextMutable().add(Msg.builder()
                    .name("scheduler")
                    .role(MsgRole.USER)
                    .textContent(header)
                    .timestamp(pushedAt)
                    .build());
            state.contextMutable().add(Msg.builder()
                    .name(AGENT_NAME)
                    .role(MsgRole.ASSISTANT)
                    .textContent(content)
                    .timestamp(pushedAt)
                    .build());
            trimTaskSessionStateContext(state);
            sessionStore().save(userId, sessionId, STATE_KEY, state);
        });
        return true;
    }

    /**
     * 展示会话的上下文只由定时任务推送追加，不会触发 Harness 压缩，
     * 超过阈值时保留最近 keep 条纯文本消息，避免上下文无限增长。
     * 含工具调用的上下文交给 Harness 压缩，防止拆散 tool_use / tool_result。
     */
    private void trimTaskSessionStateContext(AgentState state) {
        List<Msg> context = state.contextMutable();
        if (context.size() <= Math.max(1, compactionTriggerMessages)) {
            return;
        }
        boolean hasToolBlocks = context.stream().anyMatch(msg ->
                !isEmptyBlocks(msg.getContentBlocks(ToolUseBlock.class))
                        || !isEmptyBlocks(msg.getContentBlocks(ToolResultBlock.class)));
        if (hasToolBlocks) {
            return;
        }
        int keep = Math.max(1, Math.min(compactionKeepMessages, context.size()));
        context.subList(0, context.size() - keep).clear();
    }

    private static boolean isEmptyBlocks(List<?> blocks) {
        return blocks == null || blocks.isEmpty();
    }

    /**
     * 提取工具结果中的文本块。
     */
    private String textOf(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        return blocks.stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining("\n"));
    }

    /**
     * 提取 Agent 返回消息中的文本块。
     */
    private String textOf(Msg msg) {
        if (msg == null) {
            return "";
        }
        List<TextBlock> blocks = msg.getContentBlocks(TextBlock.class);
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        return blocks.stream()
                .map(TextBlock::getText)
                .collect(Collectors.joining("\n"));
    }

    /**
     * 用户确认/拒绝危险工具后继续或终止本次对话。
     *
     * @param userId      用户 ID
     * @param sessionId   会话 ID
     * @param approved    true=同意执行，false=拒绝并终止
     * @param toolCallIds 需要确认的工具调用 ID；为空时处理全部待确认调用
     */
    public Flux<ChatEvent> confirm(String userId,
                                   String sessionId,
                                   boolean approved,
                                   List<String> toolCallIds) {
        HarnessAgent agent = runningAgent.get(agentKey(userId, sessionId));
        if (agent == null) {
            // 服务重启等场景下 agent 已不存在：放弃待确认的调用，避免会话永久卡住
            List<ToolUseBlock> stale = askingToolCalls(userId, sessionId, toolCallIds);
            if (!stale.isEmpty()) {
                denyToolCalls(userId, sessionId, stale);
                persistSession(userId, sessionId);
            }
            return Flux.just(
                    ChatEvent.text("待确认的调用已失效（服务可能已重启），已放弃执行该危险工具，可继续对话。", false),
                    ChatEvent.complete());
        }
        return Flux.defer(() -> {
            List<ToolUseBlock> askingCalls = askingToolCalls(userId, sessionId, toolCallIds);
            if (askingCalls.isEmpty()) {
                runningAgent.remove(agentKey(userId, sessionId));
                return Flux.just(
                        ChatEvent.error("待确认的工具调用已失效，请重新发起对话"),
                        ChatEvent.complete());
            }
            if (!approved) {
                denyToolCalls(userId, sessionId, askingCalls);
                persistSession(userId, sessionId);
                runningAgent.remove(agentKey(userId, sessionId));
                log.info("用户 {} 会话 {} 拒绝执行危险工具 {}", userId, sessionId,
                        askingCalls.stream().map(ToolUseBlock::getName).toList());
                return Flux.just(
                        ChatEvent.text("已拒绝执行危险工具，本次对话终止。", false),
                        ChatEvent.complete());
            }

            RuntimeContext context = RuntimeContext.builder()
                    .userId(userId)
                    .sessionId(sessionId)
                    .build();
            // 同意执行的用户消息会写入 AgentState，作为确认记录
            Msg confirmMsg = Msg.builder()
                    .name(userId)
                    .role(MsgRole.USER)
                    .textContent("[工具确认] 同意执行危险工具 "
                            + askingCalls.stream().map(ToolUseBlock::getName).collect(Collectors.joining(", ")))
                    .metadata(Map.<String, Object>of(Msg.METADATA_CONFIRM_RESULTS,
                            askingCalls.stream()
                                    .map(call -> new ConfirmResult(true, call))
                                    .toList()))
                    .build();
            log.info("用户 {} 会话 {} 同意执行危险工具 {}", userId, sessionId,
                    askingCalls.stream().map(ToolUseBlock::getName).toList());
            Map<String, StringBuilder> toolArgs = new HashMap<>();
            Map<String, StringBuilder> toolResults = new HashMap<>();
            return handleStreamResult(agent, userId, sessionId,
                    agent.streamEvents(confirmMsg, context), toolArgs, toolResults);
        }).onErrorResume(throwable -> Flux.just(
                ChatEvent.error(StringUtils.hasText(throwable.getMessage())
                        ? throwable.getMessage()
                        : throwable.getClass().getSimpleName()),
                ChatEvent.complete()));
    }

    /**
     * 查询当前会话等待确认的危险工具调用，供页面刷新后恢复确认卡片。
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @return 待确认的危险工具调用列表
     */
    public List<Map<String, Object>> pendingConfirmations(String userId, String sessionId) {
        return askingToolCalls(userId, sessionId, null).stream()
                .map(call -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("toolId", call.getId());
                    item.put("toolName", call.getName());
                    item.put("toolInput", call.getInput() == null ? Map.of() : call.getInput());
                    item.put("dangerous", true);
                    return item;
                })
                .toList();
    }

    /**
     * 从 AgentState 中找出标记为 ASKING 且尚未有工具结果的工具调用。
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param toolCallIds 工具调用 ID 列表，为空时查询所有待确认工具调用
     * @return 待确认的危险工具调用列表
     */
    private List<ToolUseBlock> askingToolCalls(String userId, String sessionId, List<String> toolCallIds) {
        // 查询待确认工具调用时，若指定了工具调用 ID 列表，则仅返回这些 ID 对应的工具调用
        Set<String> ids = toolCallIds == null ? Set.of() : new HashSet<>(toolCallIds);
        List<Msg> context = sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class)
                .map(AgentState::getContext)
                .orElse(List.of());
        // answeredIds 包含已产生工具结果（含调用拒绝产生的 DENIED 结果）的所有工具调用 ID
        // 已产生工具结果（含拒绝产生的 DENIED 结果）的调用不再视为待确认
        Set<String> answeredIds = context.stream()
                .flatMap(msg -> msg.getContent().stream())
                .filter(ToolResultBlock.class::isInstance)
                .map(ToolResultBlock.class::cast)
                .map(ToolResultBlock::getId)
                .collect(Collectors.toSet());
                // 过滤出没有调用结果的context，也就是过滤出包含 ASKING 状态的且 ID 不在 answeredIds 中的工具调用，
        return context.stream()
                .flatMap(msg -> msg.getContent().stream())
                .filter(ToolUseBlock.class::isInstance)
                .map(ToolUseBlock.class::cast)
                .filter(call -> call.getState() == ToolCallState.ASKING)
                .filter(call -> !answeredIds.contains(call.getId()))
                .filter(call -> ids.isEmpty() || ids.contains(call.getId()))
                .toList();
    }

    /**
     * 拒绝执行：把待确认工具调用标记为 DENIED 的工具结果写入 AgentState，
     * 让历史记录中保留“终止调用”这一动作，并解除待确认状态。
     */
    private void denyToolCalls(String userId, String sessionId, List<ToolUseBlock> askingCalls) {
        AgentState state = sessionStore().get(userId, sessionId, STATE_KEY, AgentState.class)
                .orElseGet(() -> AgentState.builder()
                        .userId(userId)
                        .sessionId(sessionId)
                        .context(new ArrayList<>())
                        .build());
        state.contextMutable().add(Msg.builder()
                .name(userId)
                .role(MsgRole.USER)
                .textContent("[工具确认] 拒绝执行危险工具 "
                        + askingCalls.stream().map(ToolUseBlock::getName).collect(Collectors.joining(", ")))
                .build());
        List<ContentBlock> results = askingCalls.stream()
                .map(call -> (ContentBlock) ToolResultBlock.builder()
                        .id(call.getId())
                        .name(call.getName())
                        .state(ToolResultState.DENIED)
                        .output(TextBlock.builder()
                                .text("用户拒绝执行该危险工具，本次对话已终止。")
                                .build())
                        .metadata(Map.<String, Object>of("decision", "DENIED"))
                        .build())
                .toList();
        state.contextMutable().add(Msg.builder()
                .name("tool")
                .role(MsgRole.TOOL)
                .content(results)
                .build());
        sessionStore().save(userId, sessionId, STATE_KEY, state);
    }

    /**
     * 中断当前会话的运行
     * @param userId 用户 ID
     * @param sessionId 会话 ID
     * @return 是否真的中断了运行
     */
    public boolean interrupt(String userId, String sessionId) {
        //从正在运行的 Agent 中提取agent
        HarnessAgent agent = runningAgent.get(agentKey(userId, sessionId));
        //判断agent是否为空
        if (agent == null) {
            return false;
        }
        // 必须点名 userId、sessionId：无参 interrupt() 会打到 (__anon__, defaultSessionId) 槽位，打不断真正运行的会话
        agent.interrupt(userId, sessionId);
        return true;
    }

    /**
     * 运行中 Agent 的索引键：同一用户、同一会话对应同一个 Agent
     * @param userId 用户 ID
     * @param sessionId 会话 ID
     */
    private String agentKey(String userId, String sessionId) {
        return userId + ":" + sessionId;
    }


    /*
     * `agent.stream(Msg)` （旧`StreamableAgent` API）返回的是`Flux<Event>` ，其中`Event` 只带每轮结束后的 Msg 快照 ，
     * 要自己解析`EventType.REASONING` + 内容块再拼字符串，正是你之前那段`flatMap` 的写法。AgentScope 2.0.1 提供了新的事件流 API`streamEvents` ，
     * 直接推细粒度的增量事件，不需要再解 Msg。
     * */
    /*public Flux<String> chatByStreamOld(String modelType, String message) {
        HarnessAgent agent = createAgent(modelType);
        return agent.stream(Msg.builder().textContent(message).build())
                .flatMap(event -> {
                    Msg msg = event.getMessage();
                    switch (event.getType()) {
                        case REASONING -> {
                            List<TextBlock> textBlocks = msg.getContentBlocks(TextBlock.class);
                            String content = Optional.ofNullable(textBlocks)
                                    .stream()
                                    .filter(v -> !v.isEmpty())
                                    .flatMap(List::stream)
                                    .map(TextBlock::getText)
                                    .collect(Collectors.joining());
                            if(StringUtils.hasText(content)) {
                                return Flux.just(content);
                            }
                        }
                    }
                    return Flux.just("");
                });
    }*/
    public Flux<String> chatByStream(String modelType, String message, String userId, String sessionId) {
        HarnessAgent agent = createAgent(modelType, userId, sessionId, message);
        return agent.streamEvents(Msg.builder().textContent(message).build())
                .ofType(TextBlockDeltaEvent.class)
                .map(TextBlockDeltaEvent::getDelta)
                .filter(StringUtils::hasText);
    }
}
