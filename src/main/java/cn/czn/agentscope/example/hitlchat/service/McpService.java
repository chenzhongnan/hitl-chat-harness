package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.dto.McpServer;
import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository;
import cn.czn.agentscope.example.hitlchat.repository.McpServerRepository;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpTool;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * MCP 服务管理。
 *
 * <p>职责：
 * <ul>
 *     <li>启动时从 MySQL 读取已保存的 MCP 并注册到共享 Toolkit；</li>
 *     <li>新增 MCP 时先写库，再创建客户端并注册工具；注册失败回滚数据库记录；</li>
 *     <li>删除 MCP 时先从 Toolkit 移除工具并关闭客户端，再删除数据库记录；</li>
 *     <li>应用关闭时释放所有 MCP 连接。</li>
 * </ul>
 *
 * <p>Agent 每次对话都通过 {@code toolkit.copy()} 复制共享工具，
 * 因此这里注册的 MCP 工具会自动出现在后续对话的可用工具中。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpService implements ApplicationRunner {

    /**
     * MCP 名称用于唯一标识配置，限制为字母、数字、下划线和中划线
     */
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    /**
     * Windows 下这些命令实际是 .cmd 脚本，Java 无法直接启动，需要通过 cmd.exe /c 执行
     */
    private static final Set<String> SHELL_COMMANDS =
            Set.of("npx", "npm", "yarn", "pnpm", "corepack", "bunx");

    /**
     * 未配置重试次数时使用的默认值
     */
    private static final int DEFAULT_RETRY_COUNT = 3;

    /**
     * 重试次数上限
     */
    private static final int MAX_RETRY_COUNT = 10;

    /**
     * 每次重试前的等待时间
     */
    private static final long RETRY_INTERVAL_MS = 1000L;

    /**
     * 巡检线程调度间隔：每个 MCP 的实际探测时间由各自状态控制
     */
    private static final long HEALTH_CHECK_TICK_MS = 10_000L;

    /**
     * 连接正常时的探测间隔
     */
    private static final long HEALTHY_PROBE_INTERVAL_MS = 60_000L;

    /**
     * 首次探测失败后的复核间隔：单次失败不重连，避免网络抖动造成反复断开
     */
    private static final long PROBE_CONFIRM_INTERVAL_MS = 15_000L;

    /**
     * 连续探测失败达到该次数才判定为断开
     */
    private static final int PROBE_FAILURE_THRESHOLD = 2;

    /**
     * 单次连通性探测超时时间
     */
    private static final long HEALTH_CHECK_TIMEOUT_SECONDS = 20L;

    /**
     * 重连失败后的退避时间：起始值 / 上限
     */
    private static final long RECONNECT_BACKOFF_START_MS = 60_000L;
    private static final long RECONNECT_BACKOFF_MAX_MS = 600_000L;

    /**
     * Token 变更后等待 MCP 重连完成的最长时间（秒），超时由后台继续重连
     */
    private static final long REFRESH_WAIT_SECONDS = 20L;

    private final McpServerRepository mcpServerRepository;

    private final Toolkit toolkit;

    private final AuthTokenService authTokenService;

    /**
     * 已注册的 MCP 客户端名称，应用关闭时逐个释放
     */
    private final Set<String> registeredClients = ConcurrentHashMap.newKeySet();

    /**
     * 客户端名称 → 当前已连接的客户端实例，用于连接巡检
     */
    private final Map<String, McpClientWrapper> clients = new ConcurrentHashMap<>();

    /**
     * 客户端名称 → 期望保持连接的配置；注册失败时保留，供巡检自动重连
     */
    private final Map<String, McpServer> managedServers = new ConcurrentHashMap<>();

    /**
     * 客户端名称 → 巡检状态（连续失败次数、下次探测时间、重连退避）
     */
    private final Map<String, ConnState> connStates = new ConcurrentHashMap<>();

    /**
     * 巡检状态：只在巡检线程内读写
     */
    private static final class ConnState {
        private int failures;
        private long nextCheckAt;
        private long backoffMs;
        private boolean down;
    }

    /**
     * 连接巡检线程：定期探测并在断开时重连
     */
    private final ScheduledExecutorService healthChecker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mcp-health-check");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Token 更新后的 MCP 重连任务串行执行，避免并发重连冲突
     */
    private final ExecutorService refreshExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mcp-token-refresh");
        thread.setDaemon(true);
        return thread;
    });

    @Override
    public void run(ApplicationArguments args) {
        List<McpServer> servers;
        try {
            servers = mcpServerRepository.findAll();
        } catch (Exception e) {
            log.error("读取 MCP 列表失败，请确认 MySQL 可用且已执行 docs/mcp-mysql.sql", e);
            return;
        }
        for (McpServer server : servers) {
            if (Boolean.FALSE.equals(server.getEnabled())) {
                continue;
            }
            // 先登记期望连接，注册失败时由巡检线程持续重试
            managedServers.put(clientName(server), server);
            try {
                register(server);
            } catch (Exception e) {
                log.warn("MCP [{}] 启动注册失败：{}", server.getName(), errorMessage(e));
                log.debug("MCP [{}] 注册异常详情", server.getName(), e);
            }
        }
        log.info("MCP 启动加载完成，共 {} 个配置", servers.size());
        healthChecker.scheduleWithFixedDelay(this::checkConnections,
                HEALTH_CHECK_TICK_MS, HEALTH_CHECK_TICK_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * MCP 列表，数据来自 MySQL，并附带各 MCP 当前已注册的工具名。
     */
    public List<McpServer> list(String creator) {
        List<McpServer> servers = mcpServerRepository.findAllByCreator(creator);
        Map<String, List<String>> toolsByClient = new HashMap<>();
        for (String toolName : toolkit.getToolNames()) {
            if (toolkit.getTool(toolName) instanceof McpTool mcpTool) {
                toolsByClient.computeIfAbsent(mcpTool.getClientName(), key -> new ArrayList<>()).add(toolName);
            }
        }
        for (McpServer server : servers) {
            server.setTools(toolsByClient.getOrDefault(clientName(server), List.of()));
        }
        return servers;
    }

    /**
     * Token 变更后，重连使用这些认证类别的 MCP，使新的 Authorization 生效。
     * 多个类别会去重并串行处理；调用方等待重连完成（最多 {@value #REFRESH_WAIT_SECONDS} 秒），
     * 保证 Token 保存/删除接口返回时，工具列表与 MCP 状态已按新 Token 刷新。
     */
    public void refreshByCategory(String... categories) {
        Set<String> targets = new LinkedHashSet<>();
        for (String category : categories) {
            if (StringUtils.hasText(category)) {
                targets.add(category);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        try {
            refreshExecutor.submit(() -> {
                for (String category : targets) {
                    refreshCategoryNow(category);
                }
            }).get(REFRESH_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("等待 MCP 重连超时（{} 秒），重连仍在后台继续：{}", REFRESH_WAIT_SECONDS, targets);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.warn("等待 MCP 重连时出错：{}", errorMessage(e.getCause()));
        }
    }

    private void refreshCategoryNow(String category) {
        List<McpServer> servers;
        try {
            servers = mcpServerRepository.findAll();
        } catch (Exception e) {
            log.warn("Token 更新后读取 MCP 列表失败：{}", e.getMessage());
            return;
        }
        for (McpServer server : servers) {
            if (Boolean.FALSE.equals(server.getEnabled()) || !category.equals(server.getCategory())) {
                continue;
            }
            try {
                unregister(server);
                register(server);
                managedServers.put(clientName(server), server);
                log.info("类别[{}]的 Token 已更新，MCP [{}] 已重新连接", category, server.getName());
            } catch (Exception e) {
                log.warn("类别[{}]的 Token 更新后重连 MCP [{}] 失败：{}",
                        category, server.getName(), errorMessage(e));
            }
        }
    }

    /**
     * 新增 MCP：先写入数据库，再初始化客户端并注册工具。
     * 注册失败时删除刚写入的记录，保证数据库与运行时一致。
     */
    public synchronized McpServer add(McpServer server, String creator) {
        normalize(server);
        validate(server);
        server.setCreatedBy(creator);
        server.setUpdatedBy(creator);
        if (mcpServerRepository.findByName(server.getName()).isPresent()) {
            throw new IllegalArgumentException("MCP 名称已存在：" + server.getName());
        }

        long id = mcpServerRepository.insert(server);
        if (id <= 0) {
            throw new IllegalStateException("MCP 写入数据库后未获取到主键");
        }
        server.setId(id);
        managedServers.put(clientName(server), server);
        try {
            register(server);
        } catch (RuntimeException e) {
            managedServers.remove(clientName(server));
            mcpServerRepository.deleteById(id);
            throw new IllegalStateException("MCP 注册失败：" + errorMessage(e), e);
        }
        log.info("MCP [{}] 添加成功，传输方式：{}", server.getName(), server.getTransport());
        return server;
    }

    /**
     * 更新 MCP 配置：先按新配置重建运行时客户端，成功后再写回数据库；
     * 任一步失败都会尽力恢复旧配置，避免数据库与运行时不一致。
     */
    public synchronized McpServer update(long id, McpServer server, String creator) {
        McpServer existing = mcpServerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("MCP 不存在：" + id));
        if (!creator.equals(existing.getCreatedBy())) {
            throw new IllegalArgumentException("MCP 不存在：" + id);
        }
        normalize(server);
        validate(server);
        server.setId(id);
        server.setCreatedBy(existing.getCreatedBy());
        server.setUpdatedBy(creator);
        mcpServerRepository.findByName(server.getName())
                .filter(other -> !other.getId().equals(id))
                .ifPresent(other -> {
                    throw new IllegalArgumentException("MCP 名称已存在：" + server.getName());
                });

        boolean wasRegistered = registeredClients.contains(clientName(existing));
        if (wasRegistered) {
            unregister(existing);
        }
        managedServers.remove(clientName(existing));

        boolean registeredNew = false;
        if (!Boolean.FALSE.equals(server.getEnabled())) {
            managedServers.put(clientName(server), server);
            try {
                register(server);
                registeredNew = true;
            } catch (RuntimeException e) {
                managedServers.remove(clientName(server));
                restoreRegistration(existing, wasRegistered);
                throw new IllegalStateException("MCP 更新失败：" + errorMessage(e), e);
            }
        }

        try {
            if (mcpServerRepository.update(server) == 0) {
                throw new IllegalStateException("MCP 不存在：" + id);
            }
        } catch (RuntimeException e) {
            if (registeredNew) {
                unregister(server);
                managedServers.remove(clientName(server));
            }
            restoreRegistration(existing, wasRegistered);
            throw e;
        }

        log.info("MCP [{}] 更新成功，传输方式：{}，启用：{}",
                server.getName(), server.getTransport(), server.getEnabled());
        return server;
    }

    private void restoreRegistration(McpServer server, boolean wasRegistered) {
        if (!wasRegistered) {
            return;
        }
        managedServers.put(clientName(server), server);
        try {
            register(server);
        } catch (Exception e) {
            log.warn("恢复 MCP [{}] 的旧配置失败：{}", server.getName(), errorMessage(e));
        }
    }

    /**
     * 删除 MCP：移除对应工具并关闭客户端，再删除数据库记录。
     */
    public synchronized void delete(long id, String creator) {
        McpServer server = mcpServerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("MCP 不存在：" + id));
        if (!creator.equals(server.getCreatedBy())) {
            throw new IllegalArgumentException("MCP 不存在：" + id);
        }
        unregister(server);
        managedServers.remove(clientName(server));
        connStates.remove(clientName(server));
        mcpServerRepository.deleteById(id);
        log.info("MCP [{}] 已删除", server.getName());
    }

    /**
     * 按配置的重试次数连接 MCP；全部失败后抛出包含失败原因的异常。
     */
    private synchronized void register(McpServer server) {
        int retries = server.getRetryCount() == null
                ? DEFAULT_RETRY_COUNT : Math.max(0, server.getRetryCount());
        RuntimeException lastError = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                registerOnce(server);
                if (attempt > 0) {
                    log.info("MCP [{}] 第 {} 次重试连接成功", server.getName(), attempt);
                }
                return;
            } catch (RuntimeException e) {
                lastError = e;
                if (attempt == retries) {
                    break;
                }
                log.warn("MCP [{}] 连接失败（第 {}/{} 次尝试）：{}，{}ms 后重试",
                        server.getName(), attempt + 1, retries + 1, errorMessage(e), RETRY_INTERVAL_MS);
                try {
                    Thread.sleep(RETRY_INTERVAL_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new IllegalStateException("MCP 连接失败，已重试 " + retries + " 次：" + errorMessage(lastError),
                lastError);
    }

    /**
     * 根据配置创建 MCP 客户端并注册其全部工具。
     */
    private void registerOnce(McpServer server) {
        McpClientBuilder builder = McpClientBuilder.create(clientName(server));
        String transport = server.getTransport() == null ? "" : server.getTransport().toLowerCase(Locale.ROOT);
        switch (transport) {
            case "stdio" -> {
                List<String> args = new ArrayList<>(safeList(server.getArgs()));
                String command = server.getCommand();
                if (WINDOWS && needsShell(command)) {
                    // 例如 npx 实际是 npx.cmd，需要通过 cmd.exe /c 启动
                    args.add(0, command);
                    args.add(0, "/c");
                    command = "cmd.exe";
                }
                builder.stdioTransport(command, args, safeMap(server.getEnv()));
            }
            case "sse" -> builder.sseTransport(server.getUrl())
                    .headers(authHeaders(server))
                    .queryParams(safeMap(server.getQueryParams()));
            case "http" -> builder.streamableHttpTransport(server.getUrl())
                    .headers(authHeaders(server))
                    .queryParams(safeMap(server.getQueryParams()));
            default -> throw new IllegalArgumentException("不支持的传输方式：" + server.getTransport());
        }

        McpClientWrapper wrapper = builder.buildSync();
        try {
            if (server.getEnableTools() != null && !server.getEnableTools().isEmpty()) {
                // 仅注册指定的远端工具
                toolkit.registration()
                        .mcpClient(wrapper)
                        .enableTools(server.getEnableTools())
                        .apply();
            } else {
                toolkit.registerMcpClient(wrapper).block();
            }
        } catch (RuntimeException e) {
            // 注册流程内部会初始化客户端；失败时客户端未被 Toolkit 托管，需要主动关闭
            try {
                wrapper.close();
            } catch (Exception closeError) {
                log.warn("关闭注册失败的 MCP 客户端 [{}] 时出错：{}", server.getName(), closeError.getMessage());
            }
            throw e;
        }
        registeredClients.add(clientName(server));
        clients.put(clientName(server), wrapper);
        markHealthy(clientName(server), HEALTHY_PROBE_INTERVAL_MS);
    }

    /**
     * 连接时按类别从 auth_config 动态取 token，以 Bearer 方式注入；
     * 未配置类别或取不到 token 时不添加 Authorization。
     */
    private Map<String, String> authHeaders(McpServer server) {
        if (!StringUtils.hasText(server.getCategory())) {
            return Map.of();
        }
        String token = authTokenService.validToken(server.getCategory()).orElse(null);
        if (!StringUtils.hasText(token)) {
            log.warn("MCP [{}] 未获取到类别[{}]的 token，将不带 Authorization 连接",
                    server.getName(), server.getCategory());
            return Map.of();
        }
        return Map.of("Authorization", "Bearer " + token);
    }

    /**
     * 从 Toolkit 移除该 MCP 的全部工具并关闭客户端。
     */
    private synchronized void unregister(McpServer server) {
        String clientName = clientName(server);
        try {
            toolkit.removeMcpClient(clientName).block();
        } catch (Exception e) {
            log.warn("移除 MCP 客户端 [{}] 时出错：{}", clientName, e.getMessage());
        }
        registeredClients.remove(clientName);
        clients.remove(clientName);
    }

    /**
     * 巡检已登记 MCP：单次探测失败只复核、不重连；连续失败才判定断开并重连。
     * 重连失败按 1→2→4→8→10 分钟退避，避免对不可达服务持续刷日志。
     */
    private void checkConnections() {
        long now = System.currentTimeMillis();
        for (McpServer server : List.copyOf(managedServers.values())) {
            String name = clientName(server);
            ConnState state = connStates.computeIfAbsent(name, key -> new ConnState());
            if (now < state.nextCheckAt) {
                continue;
            }
            if (isAlive(clients.get(name))) {
                if (state.down) {
                    log.info("MCP [{}] 连接已恢复", server.getName());
                }
                markHealthy(name, HEALTHY_PROBE_INTERVAL_MS);
                continue;
            }
            state.failures++;
            if (state.failures < PROBE_FAILURE_THRESHOLD) {
                state.nextCheckAt = now + PROBE_CONFIRM_INTERVAL_MS;
                continue;
            }
            if (!state.down) {
                state.down = true;
                log.warn("MCP [{}] 连接不可用，开始自动重连", server.getName());
            }
            try {
                synchronized (this) {
                    // 巡检期间配置可能已被删除或更新，这里以最新登记为准
                    McpServer current = managedServers.get(name);
                    if (current == null || isAlive(clients.get(name))) {
                        continue;
                    }
                    unregister(current);
                    register(current);
                }
                log.info("MCP [{}] 自动重连成功", server.getName());
            } catch (RuntimeException e) {
                state.backoffMs = state.backoffMs == 0
                        ? RECONNECT_BACKOFF_START_MS
                        : Math.min(state.backoffMs * 2, RECONNECT_BACKOFF_MAX_MS);
                state.nextCheckAt = now + state.backoffMs;
                log.warn("MCP [{}] 自动重连失败，{} 秒后重试：{}",
                        server.getName(), state.backoffMs / 1000, errorMessage(e));
            }
        }
    }

    /**
     * 标记连接正常：清零失败计数与退避，并推迟下一次探测。
     */
    private void markHealthy(String name, long delayMs) {
        ConnState state = connStates.computeIfAbsent(name, key -> new ConnState());
        state.failures = 0;
        state.backoffMs = 0;
        state.down = false;
        state.nextCheckAt = System.currentTimeMillis() + delayMs;
    }

    /**
     * 通过一次 listTools 调用探测连接是否可用；超时或异常都视为断开。
     */
    private boolean isAlive(McpClientWrapper wrapper) {
        if (wrapper == null) {
            return false;
        }
        try {
            return wrapper.listTools().block(Duration.ofSeconds(HEALTH_CHECK_TIMEOUT_SECONDS)) != null;
        } catch (Exception e) {
            log.debug("MCP 连通性探测失败：{}", e.getMessage());
            return false;
        }
    }

    @PreDestroy
    public void destroy() {
        healthChecker.shutdownNow();
        refreshExecutor.shutdownNow();
        for (String clientName : registeredClients) {
            try {
                toolkit.removeMcpClient(clientName).block();
            } catch (Exception e) {
                log.warn("关闭 MCP 客户端 [{}] 时出错：{}", clientName, e.getMessage());
            }
        }
        registeredClients.clear();
        clients.clear();
        managedServers.clear();
        connStates.clear();
    }

    /**
     * 客户端名称使用数据库主键，避免名称改动导致无法移除。
     */
    private String clientName(McpServer server) {
        return "mcp-" + server.getId();
    }

    private void normalize(McpServer server) {
        server.setName(server.getName() == null ? null : server.getName().trim());
        server.setTransport(server.getTransport() == null
                ? null : server.getTransport().trim().toLowerCase(Locale.ROOT));
        server.setCommand(server.getCommand() == null ? null : server.getCommand().trim());
        server.setUrl(server.getUrl() == null ? null : server.getUrl().trim());
        server.setCategory(server.getCategory() == null ? null : server.getCategory().trim());
        if (server.getEnabled() == null) {
            server.setEnabled(true);
        }
        if (server.getRetryCount() == null) {
            server.setRetryCount(DEFAULT_RETRY_COUNT);
        }
    }

    private void validate(McpServer server) {
        if (!StringUtils.hasText(server.getName()) || !NAME_PATTERN.matcher(server.getName()).matches()) {
            throw new IllegalArgumentException("MCP 名称只能包含字母、数字、下划线和中划线，长度 1-64");
        }
        String transport = server.getTransport();
        if (!"stdio".equals(transport) && !"sse".equals(transport) && !"http".equals(transport)) {
            throw new IllegalArgumentException("传输方式只能是 stdio、sse 或 http");
        }
        if ("stdio".equals(transport)) {
            if (!StringUtils.hasText(server.getCommand())) {
                throw new IllegalArgumentException("STDIO 模式必须填写启动命令");
            }
        } else {
            if (!StringUtils.hasText(server.getUrl())) {
                throw new IllegalArgumentException("SSE/HTTP 模式必须填写服务地址");
            }
            if (!server.getUrl().startsWith("http://") && !server.getUrl().startsWith("https://")) {
                throw new IllegalArgumentException("服务地址必须以 http:// 或 https:// 开头");
            }
        }
        if (StringUtils.hasText(server.getCategory())
                && !AuthConfigRepository.CATEGORIES.contains(server.getCategory())) {
            throw new IllegalArgumentException("类别仅支持：" + String.join("、", AuthConfigRepository.CATEGORIES));
        }
        if (server.getRetryCount() < 0 || server.getRetryCount() > MAX_RETRY_COUNT) {
            throw new IllegalArgumentException("重试次数需在 0-" + MAX_RETRY_COUNT + " 之间");
        }
    }

    private List<String> safeList(List<String> values) {
        return values == null ? List.of() : values;
    }

    private Map<String, String> safeMap(Map<String, String> values) {
        return values == null ? Map.of() : values;
    }

    /**
     * 判断 Windows 下命令是否是批处理脚本或需要 shell 执行的包管理器命令。
     */
    private boolean needsShell(String command) {
        String lower = command.toLowerCase(Locale.ROOT);
        int slash = Math.max(lower.lastIndexOf('\\'), lower.lastIndexOf('/'));
        String fileName = slash >= 0 ? lower.substring(slash + 1) : lower;
        return fileName.endsWith(".cmd")
                || fileName.endsWith(".bat")
                || SHELL_COMMANDS.contains(fileName);
    }

    /**
     * 拼接异常链上的有效信息，避免只返回框架的通用错误。
     */
    private String errorMessage(Throwable throwable) {
        StringBuilder message = new StringBuilder();
        Set<Throwable> seen = ConcurrentHashMap.newKeySet();
        for (Throwable current = throwable; current != null && seen.add(current); current = current.getCause()) {
            String detail = current.getMessage();
            if (StringUtils.hasText(detail) && message.indexOf(detail) < 0) {
                if (!message.isEmpty()) {
                    message.append(" -> ");
                }
                message.append(detail);
            }
        }
        return message.isEmpty() ? throwable.getClass().getSimpleName() : message.toString();
    }
}
