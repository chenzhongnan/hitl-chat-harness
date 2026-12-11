package cn.czn.agentscope.example.hitlchat.service;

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
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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
     */
    public AgentStateStore agentStateStore(String agentName) {
        return agentStateStores.computeIfAbsent(agentName,
                name -> new JsonFileAgentStateStore(root.resolve(safeSegment(name))));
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
            markdown.append(ROLE_HEADING).append(message.get("role")).append('\n')
                    .append(message.getOrDefault("text", "")).append("\n\n");
        }
        atomicWrite(sessionFile(agentName, userId, sessionId), markdown.toString());
    }

    /**
     * 读取会话记忆，返回按顺序排列的 role / text 消息。
     */
    public List<Map<String, String>> readSession(String agentName, String userId, String sessionId) {
        Path file = sessionFile(agentName, userId, sessionId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<Map<String, String>> messages = new ArrayList<>();
            String role = null;
            StringBuilder text = new StringBuilder();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.startsWith(ROLE_HEADING)) {
                    addMessage(messages, role, text);
                    role = line.substring(ROLE_HEADING.length()).trim();
                    text.setLength(0);
                } else if (role != null) {
                    text.append(line).append('\n');
                }
            }
            addMessage(messages, role, text);
            return messages;
        } catch (IOException e) {
            log.warn("读取会话记忆失败：{}", file, e);
            return List.of();
        }
    }

    /**
     * 删除单个会话目录，并清理空的用户目录与 agent 目录。
     *
     * @return 会话记忆是否存在并被删除
     */
    public boolean deleteSession(String agentName, String userId, String sessionId) {
        Path sessionDir = sessionFile(agentName, userId, sessionId).getParent();
        if (!Files.isDirectory(sessionDir)) {
            return false;
        }
        deleteRecursively(sessionDir);
        Path userDir = sessionDir.getParent();
        deleteIfEmpty(userDir);
        deleteIfEmpty(userDir.getParent());
        return true;
    }

    /**
     * 清理指定用户在指定 agent 下的全部会话记忆。
     *
     * @return 删除的会话数量
     */
    public int clearUserSessions(String agentName, String userId) {
        Path userDir = root.resolve(safeSegment(agentName)).resolve(safeSegment(userId));
        if (!Files.isDirectory(userDir)) {
            return 0;
        }
        int deleted = 0;
        try (Stream<Path> children = Files.list(userDir)) {
            for (Path child : (Iterable<Path>) children.filter(Files::isDirectory)::iterator) {
                deleteRecursively(child);
                deleted++;
            }
        } catch (IOException e) {
            log.warn("清理会话记忆失败：{}", userDir, e);
            return deleted;
        }
        deleteIfEmpty(userDir);
        return deleted;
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

    private static void addMessage(List<Map<String, String>> messages, String role, StringBuilder text) {
        if (!StringUtils.hasText(role)) {
            return;
        }
        String content = text.toString().strip();
        if (!content.isEmpty()) {
            messages.add(Map.of("role", role.toLowerCase(Locale.ROOT), "text", content));
        }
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

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(WorkspaceSessionStore::deleteQuietly);
        } catch (IOException e) {
            log.warn("删除目录失败：{}", dir, e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("删除失败：{}", path, e);
        }
    }

    private static void deleteIfEmpty(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> children = Files.list(dir)) {
            if (children.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) {
            // 目录非空或被占用时保留
        }
    }

    private static String safeSegment(String value) {
        String segment = StringUtils.hasText(value) ? value : "default";
        segment = INVALID_SEGMENT_PATTERN.matcher(segment).replaceAll("_");
        segment = segment.replaceAll("[. ]+$", "");
        return segment.isEmpty() ? "default" : segment;
    }
}
