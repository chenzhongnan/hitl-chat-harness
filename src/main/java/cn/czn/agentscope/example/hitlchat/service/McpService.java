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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    private final McpServerRepository mcpServerRepository;

    private final Toolkit toolkit;

    private final AuthTokenService authTokenService;

    /**
     * 已注册的 MCP 客户端名称，应用关闭时逐个释放
     */
    private final Set<String> registeredClients = ConcurrentHashMap.newKeySet();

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
            try {
                register(server);
            } catch (Exception e) {
                log.warn("MCP [{}] 启动注册失败：{}", server.getName(), errorMessage(e));
                log.debug("MCP [{}] 注册异常详情", server.getName(), e);
            }
        }
        log.info("MCP 启动加载完成，共 {} 个配置", servers.size());
    }

    /**
     * MCP 列表，数据来自 MySQL，并附带各 MCP 当前已注册的工具名。
     */
    public List<McpServer> list() {
        List<McpServer> servers = mcpServerRepository.findAll();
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
     * Token 变更后，异步重连使用这些认证类别的 MCP，使新的 Authorization 尽快生效。
     * 多个类别会去重并串行处理。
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
        refreshExecutor.submit(() -> {
            for (String category : targets) {
                refreshCategoryNow(category);
            }
        });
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
    public synchronized McpServer add(McpServer server) {
        normalize(server);
        validate(server);
        if (mcpServerRepository.findByName(server.getName()).isPresent()) {
            throw new IllegalArgumentException("MCP 名称已存在：" + server.getName());
        }

        long id = mcpServerRepository.insert(server);
        if (id <= 0) {
            throw new IllegalStateException("MCP 写入数据库后未获取到主键");
        }
        server.setId(id);
        try {
            register(server);
        } catch (RuntimeException e) {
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
    public synchronized McpServer update(long id, McpServer server) {
        McpServer existing = mcpServerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("MCP 不存在：" + id));
        normalize(server);
        validate(server);
        server.setId(id);
        mcpServerRepository.findByName(server.getName())
                .filter(other -> !other.getId().equals(id))
                .ifPresent(other -> {
                    throw new IllegalArgumentException("MCP 名称已存在：" + server.getName());
                });

        boolean wasRegistered = registeredClients.contains(clientName(existing));
        if (wasRegistered) {
            unregister(existing);
        }

        boolean registeredNew = false;
        if (!Boolean.FALSE.equals(server.getEnabled())) {
            try {
                register(server);
                registeredNew = true;
            } catch (RuntimeException e) {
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
        try {
            register(server);
        } catch (Exception e) {
            log.warn("恢复 MCP [{}] 的旧配置失败：{}", server.getName(), errorMessage(e));
        }
    }

    /**
     * 删除 MCP：移除对应工具并关闭客户端，再删除数据库记录。
     */
    public synchronized void delete(long id) {
        McpServer server = mcpServerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("MCP 不存在：" + id));
        unregister(server);
        mcpServerRepository.deleteById(id);
        log.info("MCP [{}] 已删除", server.getName());
    }

    /**
     * 按配置的重试次数连接 MCP；全部失败后抛出包含失败原因的异常。
     */
    private void register(McpServer server) {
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
    private void unregister(McpServer server) {
        String clientName = clientName(server);
        try {
            toolkit.removeMcpClient(clientName).block();
        } catch (Exception e) {
            log.warn("移除 MCP 客户端 [{}] 时出错：{}", clientName, e.getMessage());
        }
        registeredClients.remove(clientName);
    }

    @PreDestroy
    public void destroy() {
        refreshExecutor.shutdownNow();
        for (String clientName : registeredClients) {
            try {
                toolkit.removeMcpClient(clientName).block();
            } catch (Exception e) {
                log.warn("关闭 MCP 客户端 [{}] 时出错：{}", clientName, e.getMessage());
            }
        }
        registeredClients.clear();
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
