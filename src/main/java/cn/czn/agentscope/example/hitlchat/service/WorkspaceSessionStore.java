package cn.czn.agentscope.example.hitlchat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 工作区会话记忆存储：把会话以 Markdown 形式落到项目根目录的 workspace 下。
 *
 * <pre>
 * workspace/
 *   skills/
 *   knowledge/
 *   {agentName}/{userId}/{sessionId}/session.md
 * </pre>
 */
@Slf4j
@Service
public class WorkspaceSessionStore {

    private static final String SESSION_FILE_NAME = "session.md";

    private static final String ROLE_HEADING = "### ";

    private static final String SKILLS_DIR = "skills";

    private static final String KNOWLEDGE_DIR = "knowledge";

    /**
     * 路径中不能出现的字符，替换为下划线，保证目录层级可读
     */
    private static final Pattern INVALID_SEGMENT_PATTERN = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path root;

    /**
     * 每个 agent 一个基于工作区文件的 AgentState 存储，会话上下文只落盘、不放内存
     */
    private final Map<String, AgentStateStore> agentStateStores = new ConcurrentHashMap<>();

    public WorkspaceSessionStore(@Value("${chat.workspace:workspace}") String workspace) {
        this.root = Path.of(workspace).toAbsolutePath().normalize();
        createDirectories(root.resolve(SKILLS_DIR));
        createDirectories(root.resolve(KNOWLEDGE_DIR));
        log.info("会话记忆工作区：{}", root);
    }

    /**
     * 会话运行时状态存储：workspace/{agentName}/{userId}/{sessionId}/agent_state.json
     *
     * <p>会话段直接使用可读名称，让状态文件与 session.md 落在同一个会话目录；
     * 首次创建时把 Harness 早先写入的 Base64URL 编码目录合并到可读目录。</p>
     */
    public AgentStateStore agentStateStore(String agentName) {
        return agentStateStores.computeIfAbsent(agentName, name -> {
            Path agentDir = root.resolve(safeSegment(name));
            mergeEncodedStateDirs(agentDir);
            return new ReadableSessionStateStore(agentDir);
        });
    }

    /**
     * 会话记忆文件：workspace/{agentName}/{userId}/{sessionId}/session.md
     */
    public Path sessionFile(String agentName, String userId, String sessionId) {
        return root.resolve(safeSegment(agentName))
                .resolve(safeSegment(userId))
                .resolve(safeSegment(sessionId))
                .resolve(SESSION_FILE_NAME);
    }

    public long lastModifiedMillis(String agentName, String userId, String sessionId) {
        Path dir = sessionFile(agentName, userId, sessionId).getParent();
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .mapToLong(file -> {
                        try {
                            return Files.getLastModifiedTime(file).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .max()
                    .orElse(0L);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 覆盖写入整个会话记忆。
     *
     * @param messages 按顺序排列的消息，每项包含 role、text
     */
    public void saveSession(String agentName, String userId, String sessionId,
                            List<Map<String, String>> messages, long updatedAt) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        StringBuilder markdown = new StringBuilder(512);
        markdown.append("# ").append(agentName).append(" 会话记忆\n\n")
                .append("- agent: ").append(agentName).append('\n')
                .append("- userId: ").append(userId).append('\n')
                .append("- sessionId: ").append(sessionId).append('\n')
                .append("- updatedAt: ").append(formatTime(updatedAt)).append("\n\n")
                .append("## 对话记录\n\n");
        for (Map<String, String> message : messages) {
            StringBuilder heading = new StringBuilder(ROLE_HEADING).append(message.get("role"));
            if (StringUtils.hasText(message.get("startedAt"))) {
                heading.append(" · start=").append(message.get("startedAt"));
            }
            if (StringUtils.hasText(message.get("finishedAt"))) {
                heading.append(" · end=").append(message.get("finishedAt"));
            }
            markdown.append(heading).append('\n')
                    .append(message.getOrDefault("text", "")).append("\n\n");
        }
        atomicWrite(sessionFile(agentName, userId, sessionId), markdown.toString());
    }

    /**
     * 读取 Harness 会话事件流（只读）：workspace/{userId}/agents/{agentName}/sessions/{sessionId}.jsonl。
     *
     * <p>仅提取 type=message 的 user / assistant 文本消息，附带事件时间（epoch 毫秒），
     * 用于旧版会话记忆缺少时间时的回填。</p>
     */
    public List<Map<String, String>> readTranscriptMessages(String agentName, String userId, String sessionId) {
        Path file = root.resolve(safeSegment(userId))
                .resolve("agents")
                .resolve(safeSegment(agentName))
                .resolve("sessions")
                .resolve(safeSegment(sessionId) + ".jsonl");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<Map<String, String>> messages = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = mapper.readTree(line);
                if (!"message".equals(node.path("type").asText())) {
                    continue;
                }
                String role = node.path("role").asText("").toLowerCase(Locale.ROOT);
                String content = node.path("content").asText("");
                JsonNode timestamp = node.get("timestamp");
                if (!StringUtils.hasText(content) || timestamp == null || !timestamp.isNumber()) {
                    continue;
                }
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    continue;
                }
                Map<String, String> item = new LinkedHashMap<>();
                item.put("role", role);
                item.put("text", content);
                item.put("timestamp", String.valueOf((long) (timestamp.asDouble() * 1000L)));
                messages.add(item);
            }
        } catch (IOException e) {
            log.warn("读取会话事件流失败：{}", file, e);
        } catch (RuntimeException e) {
            log.warn("解析会话事件流失败：{}，{}", file, e.getMessage());
        }
        return messages;
    }

    /**
     * 读取会话记忆，返回按顺序排列的 role / text 消息；
     * 标题带时间信息时同时返回 startedAt、finishedAt，兼容旧版无时间的标题。
     */
    public List<Map<String, String>> readSession(String agentName, String userId, String sessionId) {
        Path file = sessionFile(agentName, userId, sessionId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<Map<String, String>> messages = new ArrayList<>();
            String role = null;
            String startedAt = null;
            String finishedAt = null;
            StringBuilder text = new StringBuilder();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.startsWith(ROLE_HEADING) && isMessageHeading(line.substring(ROLE_HEADING.length()))) {
                    addMessage(messages, role, startedAt, finishedAt, text);
                    String heading = line.substring(ROLE_HEADING.length()).trim();
                    role = heading;
                    startedAt = null;
                    finishedAt = null;
                    int separator = heading.indexOf(" · ");
                    if (separator >= 0) {
                        role = heading.substring(0, separator).trim();
                        for (String part : heading.substring(separator + 3).split(" · ")) {
                            int eq = part.indexOf('=');
                            if (eq <= 0) {
                                continue;
                            }
                            String key = part.substring(0, eq).trim();
                            String value = part.substring(eq + 1).trim();
                            if ("start".equals(key)) {
                                startedAt = value;
                            } else if ("end".equals(key)) {
                                finishedAt = value;
                            }
                        }
                    }
                    text.setLength(0);
                } else if (role != null) {
                    text.append(line).append('\n');
                }
            }
            addMessage(messages, role, startedAt, finishedAt, text);
            return messages;
        } catch (IOException e) {
            log.warn("读取会话记忆失败：{}", file, e);
            return List.of();
        }
    }

    /**
     * 只把写入端生成的 “role · start=…” 标题识别为消息边界，
     * 避免正文里的 Markdown 小标题（如 “### 汇总表”）被误判为一条消息。
     */
    private static boolean isMessageHeading(String heading) {
        int separator = heading.indexOf(" · ");
        String role = (separator >= 0 ? heading.substring(0, separator) : heading).trim();
        return "user".equals(role) || "assistant".equals(role) || "tool".equals(role)
                || "system".equals(role) || "你".equals(role) || "助手".equals(role);
    }

    /**
     * 删除单个会话目录，并清理空的用户目录与 agent 目录。
     *
     * @return 会话记忆是否存在并被删除
     */
    public boolean deleteSession(String agentName, String userId, String sessionId) {
        String sid = safeSegment(sessionId);
        boolean removed = false;

        Path sessionDir = sessionFile(agentName, userId, sessionId).getParent();
        if (Files.isDirectory(sessionDir)) {
            removed = deleteRecursively(sessionDir);
            if (removed) {
                Path userDir = sessionDir.getParent();
                deleteIfEmpty(userDir);
                deleteIfEmpty(userDir.getParent());
            }
        }

        // Harness 记忆：workspace/{userId}/agents/{agentName}/sessions/{sessionId}.jsonl
        Path memorySessions = memorySessionsDir(agentName, userId);
        removed |= deleteIfExists(memorySessions.resolve(sid + ".jsonl"));
        removed |= deleteIfExists(memorySessions.resolve(sid + ".log.jsonl"));
        removeSessionIndexEntry(memorySessions.resolve("sessions.json"), sid);

        // Harness 会话事件：workspace/{userId}/default/{agentName}/{sessionId}
        Path stateDir = stateSessionDir(agentName, userId, sessionId);
        if (Files.isDirectory(stateDir)) {
            removed |= deleteRecursively(stateDir);
        }
        return removed;
    }

    /**
     * Harness 记忆会话目录：workspace/{userId}/agents/{agentName}/sessions
     */
    private Path memorySessionsDir(String agentName, String userId) {
        return root.resolve(safeSegment(userId))
                .resolve("agents")
                .resolve(safeSegment(agentName))
                .resolve("sessions");
    }

    /**
     * Harness 会话事件根目录：workspace/{userId}/default/{agentName}
     */
    private Path stateSessionsDir(String agentName, String userId) {
        return root.resolve(safeSegment(userId))
                .resolve("default")
                .resolve(safeSegment(agentName));
    }

    /**
     * Harness 会话事件目录：workspace/{userId}/default/{agentName}/{sessionId}
     */
    private Path stateSessionDir(String agentName, String userId, String sessionId) {
        return stateSessionsDir(agentName, userId).resolve(safeSegment(sessionId));
    }

    /**
     * 清理指定用户在指定 agent 下的全部会话记忆。
     *
     * @return 删除的会话数量
     */
    public int clearUserSessions(String agentName, String userId) {
        int deleted = 0;
        Path userDir = root.resolve(safeSegment(agentName)).resolve(safeSegment(userId));
        if (Files.isDirectory(userDir)) {
            try (Stream<Path> children = Files.list(userDir)) {
                for (Path child : (Iterable<Path>) children.filter(Files::isDirectory)::iterator) {
                    deleteRecursively(child);
                    deleted++;
                }
            } catch (IOException e) {
                log.warn("清理会话记忆失败：{}", userDir, e);
            }
            deleteIfEmpty(userDir);
        }

        // Harness 记忆文件（保留索引文件，清空其内容）
        Path memorySessions = memorySessionsDir(agentName, userId);
        deleted += deleteChildren(memorySessions, Set.of("sessions.json"));
        clearSessionIndex(memorySessions.resolve("sessions.json"));

        // Harness 会话事件目录
        deleted += deleteChildren(stateSessionsDir(agentName, userId), Set.of());
        return deleted;
    }

    /**
     * 删除最后修改时间早于保留期限的会话目录，并清理空的用户目录、agent 目录。
     *
     * <p>只处理本项目写入的 {@code session.md} 会话目录；Harness 自身的
     * memory 归档与旧会话转写由 Harness 的维护中间件按 {@code harness.memory.retention-days} 处理。</p>
     *
     * @param retentionDays 保留天数，小于等于 0 时不清理
     * @return 删除的会话数量
     */
    public int cleanupExpiredSessions(int retentionDays) {
        if (retentionDays <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - Duration.ofDays(retentionDays).toMillis();
        List<Path> expiredDirs = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root, 4)) {
            paths.filter(Files::isRegularFile)
                    .filter(path -> SESSION_FILE_NAME.equals(path.getFileName().toString()))
                    .map(Path::getParent)
                    .filter(dir -> latestModified(dir) < cutoff)
                    .forEach(expiredDirs::add);
        } catch (IOException e) {
            log.warn("扫描过期会话失败：{}", root, e);
            return 0;
        }

        int deleted = 0;
        for (Path sessionDir : expiredDirs) {
            if (!deleteRecursively(sessionDir)) {
                continue;
            }
            deleted++;
            Path userDir = sessionDir.getParent();
            if (root.equals(userDir)) {
                continue;
            }
            deleteIfEmpty(userDir);
            Path agentDir = userDir.getParent();
            if (!root.equals(agentDir)) {
                deleteIfEmpty(agentDir);
            }
        }
        return deleted;
    }

    /**
     * 目录内文件的最新修改时间；读取失败时返回当前时间，避免误删。
     */
    private static long latestModified(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .mapToLong(file -> {
                        try {
                            return Files.getLastModifiedTime(file).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .max()
                    .orElseGet(System::currentTimeMillis);
        } catch (IOException e) {
            return System.currentTimeMillis();
        }
    }

    /**
     * 删除目录下除保留文件外的所有子项，返回删除数量。
     */
    private static int deleteChildren(Path dir, Set<String> keep) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        int deleted = 0;
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (keep.contains(child.getFileName().toString())) {
                    continue;
                }
                if (Files.isDirectory(child)) {
                    deleteRecursively(child);
                } else {
                    deleteIfExists(child);
                }
                deleted++;
            }
        } catch (IOException e) {
            log.warn("删除目录内容失败：{}", dir, e);
        }
        return deleted;
    }

    private static boolean deleteIfExists(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("删除失败：{}", path, e);
            return false;
        }
    }

    /**
     * 从 Harness 记忆索引中移除指定会话，避免已删除会话仍被记忆模块引用。
     */
    private static void removeSessionIndexEntry(Path indexFile, String sessionId) {
        if (!Files.isRegularFile(indexFile)) {
            return;
        }
        ObjectMapper mapper = new ObjectMapper();
        try {
            JsonNode tree = mapper.readTree(indexFile.toFile());
            if (tree instanceof ObjectNode rootNode
                    && rootNode.get("sessions") instanceof ObjectNode sessions
                    && sessions.remove(sessionId) != null) {
                mapper.writerWithDefaultPrettyPrinter().writeValue(indexFile.toFile(), rootNode);
            }
        } catch (IOException e) {
            log.warn("更新会话记忆索引失败：{}", indexFile, e);
        }
    }

    /**
     * 清空 Harness 记忆索引中的会话列表。
     */
    private static void clearSessionIndex(Path indexFile) {
        if (!Files.isRegularFile(indexFile)) {
            return;
        }
        ObjectMapper mapper = new ObjectMapper();
        try {
            JsonNode tree = mapper.readTree(indexFile.toFile());
            if (tree instanceof ObjectNode rootNode) {
                rootNode.set("sessions", mapper.createObjectNode());
                mapper.writerWithDefaultPrettyPrinter().writeValue(indexFile.toFile(), rootNode);
            }
        } catch (IOException e) {
            log.warn("清空会话记忆索引失败：{}", indexFile, e);
        }
    }

    /**
     * 列出指定 agent、用户下的会话 id。
     */
    public Set<String> listSessionIds(String agentName, String userId) {
        Path userDir = root.resolve(safeSegment(agentName)).resolve(safeSegment(userId));
        if (!Files.isDirectory(userDir)) {
            return Set.of();
        }
        Set<String> sessionIds = new HashSet<>();
        try (Stream<Path> dirs = Files.list(userDir)) {
            for (Path dir : (Iterable<Path>) dirs.filter(Files::isDirectory)::iterator) {
                if (Files.isRegularFile(dir.resolve(SESSION_FILE_NAME))) {
                    sessionIds.add(dir.getFileName().toString());
                }
            }
        } catch (IOException e) {
            log.warn("列出会话记忆失败：{}", userDir, e);
        }
        return sessionIds;
    }

    private static void addMessage(List<Map<String, String>> messages, String role,
                                   String startedAt, String finishedAt, StringBuilder text) {
        if (!StringUtils.hasText(role)) {
            return;
        }
        String content = text.toString().strip();
        if (content.isEmpty()) {
            return;
        }
        Map<String, String> message = new LinkedHashMap<>();
        message.put("role", role.toLowerCase(Locale.ROOT));
        message.put("text", content);
        if (StringUtils.hasText(startedAt)) {
            message.put("startedAt", startedAt);
        }
        if (StringUtils.hasText(finishedAt)) {
            message.put("finishedAt", finishedAt);
        }
        messages.add(message);
    }

    private static String formatTime(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis)
                .atZone(ZoneId.systemDefault())
                .format(TIME_FORMATTER);
    }

    private void atomicWrite(Path file, String content) {
        Path dir = file.getParent();
        createDirectories(dir);
        Path tmp = dir.resolve(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("写入会话记忆失败：" + file, e);
        }
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new RuntimeException("创建目录失败：" + dir, e);
        }
    }

    /**
    * 递归删除目录及其所有子项。
     */
    private static boolean deleteRecursively(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            List<Path> ordered = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path path : ordered) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.warn("删除失败：{}", path, e);
                    return false;
                }
            }
            return !Files.exists(dir);
        } catch (IOException e) {
            log.warn("删除目录失败：{}", dir, e);
            return false;
        }
    }

    /**
     * 删除空目录。
     */
    private static void deleteIfEmpty(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        // Windows 删除后目录项可能短暂处于 delete-pending 状态，稍后重试即可
        for (int attempt = 0; attempt < 3; attempt++) {
            boolean empty;
            try (Stream<Path> children = Files.list(dir)) {
                empty = children.findAny().isEmpty();
            } catch (IOException e) {
                return;
            }
            if (!empty) {
                return;
            }
            try {
                Files.deleteIfExists(dir);
                return;
            } catch (IOException e) {
                if (attempt == 2) {
                    log.warn("删除空目录失败：{}", dir, e);
                    return;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * 会话状态目录使用可读名称：用户段沿用 Harness 的 Base64URL 规则，
     * 会话段直接使用可读名称，与 session.md 目录保持一致。
     */
    private static final class ReadableSessionStateStore extends JsonFileAgentStateStore {

        private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_\\-.]+$");

        private final Path agentDirectory;

        private ReadableSessionStateStore(Path agentDirectory) {
            super(agentDirectory);
            this.agentDirectory = agentDirectory;
        }

        @Override
        protected Path getSessionDir(String userId, String sessionId) {
            if (sessionId == null || sessionId.isBlank()) {
                throw new IllegalArgumentException("sessionId must not be blank");
            }
            String user = userId == null || userId.isBlank() ? "__anon__" : userId;
            String userSegment = SAFE_FILENAME_PATTERN.matcher(user).matches()
                    ? user
                    : Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(user.getBytes(StandardCharsets.UTF_8));
            return agentDirectory.resolve(userSegment).resolve(safeSegment(sessionId));
        }
    }

    /**
     * 把旧的 Base64URL 状态目录（含中文等非 ASCII 会话 ID）合并到可读会话目录。
     * 只处理已有 agent_state.json、且目标可读目录已存在的项，ASCII 会话目录不受影响。
     */
    private void mergeEncodedStateDirs(Path agentDir) {
        if (!Files.isDirectory(agentDir)) {
            return;
        }
        try (Stream<Path> userDirs = Files.list(agentDir)) {
            for (Path userDir : (Iterable<Path>) userDirs.filter(Files::isDirectory)::iterator) {
                mergeUserStateDirs(userDir);
            }
        } catch (IOException e) {
            log.warn("合并会话状态目录失败：{}", agentDir, e);
        }
    }

    private void mergeUserStateDirs(Path userDir) {
        try (Stream<Path> sessionDirs = Files.list(userDir)) {
            for (Path stateDir : (Iterable<Path>) sessionDirs.filter(Files::isDirectory)::iterator) {
                mergeEncodedStateDir(stateDir);
            }
        } catch (IOException e) {
            log.warn("合并会话状态目录失败：{}", userDir, e);
        }
    }

    private void mergeEncodedStateDir(Path stateDir) {
        if (!Files.isRegularFile(stateDir.resolve("agent_state.json"))) {
            return;
        }
        String sessionId = decodeEncodedSessionId(stateDir.getFileName().toString());
        if (sessionId == null) {
            return;
        }
        Path targetDir = stateDir.getParent().resolve(safeSegment(sessionId));
        if (targetDir.equals(stateDir) || !Files.isDirectory(targetDir)
                || Files.isRegularFile(targetDir.resolve("agent_state.json"))) {
            return;
        }
        try {
            try (Stream<Path> files = Files.list(stateDir)) {
                for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                    Files.move(file, targetDir.resolve(file.getFileName().toString()),
                            StandardCopyOption.REPLACE_EXISTING);
                }
            }
            deleteIfEmpty(stateDir);
            deleteIfEmpty(stateDir.getParent());
            log.info("会话状态目录已合并到可读目录：{} -> {}",
                    stateDir.getFileName(), targetDir.getFileName());
        } catch (IOException e) {
            log.warn("合并会话状态目录失败：{}", stateDir, e);
        }
    }

    /**
     * 仅识别 Harness 对非安全名称的 Base64URL 编码目录；普通 ASCII 会话名解码后
     * 不是非 ASCII 文本或无法原样回编码，会被排除。
     */
    private static String decodeEncodedSessionId(String dirName) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(dirName), StandardCharsets.UTF_8);
            boolean printable = decoded.chars().allMatch(c -> c >= 0x20 && c != 0x7F);
            boolean nonAscii = decoded.chars().anyMatch(c -> c > 0x7F);
            if (!printable || !nonAscii) {
                return null;
            }
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(decoded.getBytes(StandardCharsets.UTF_8));
            return encoded.equals(dirName) ? decoded : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String safeSegment(String value) {
        String segment = StringUtils.hasText(value) ? value : "default";
        segment = INVALID_SEGMENT_PATTERN.matcher(segment).replaceAll("_");
        segment = segment.replaceAll("[. ]+$", "");
        return segment.isEmpty() ? "default" : segment;
    }
}
