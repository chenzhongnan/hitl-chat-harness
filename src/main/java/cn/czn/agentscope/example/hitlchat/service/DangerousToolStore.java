package cn.czn.agentscope.example.hitlchat.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 危险工具清单存储。
 *
 * <p>首次启动以 {@code chat.dangerous-tools} 配置为默认值；
 * 当前端勾选/取消勾选后，清单以 JSON 形式持久化到
 * {@code {chat.workspace}/dangerous-tools.json}，
 * 页面刷新或系统重启后仍然保留，并作为工具拦截的依据。</p>
 */
@Slf4j
@Service
public class DangerousToolStore {

    private static final String FILE_NAME = "dangerous-tools.json";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final Path file;

    private final Set<String> dangerousTools = ConcurrentHashMap.newKeySet();

    public DangerousToolStore(@Value("${chat.workspace:workspace}") String workspace,
                              @Value("${chat.dangerous-tools:}") String defaults) {
        this.file = Path.of(workspace).toAbsolutePath().normalize().resolve(FILE_NAME);
        load(defaults);
    }

    /**
     * 当前危险工具清单快照。
     */
    public Set<String> all() {
        return Set.copyOf(dangerousTools);
    }

    /**
     * 判断某个工具是否为危险工具。
     */
    public boolean isDangerous(String toolName) {
        return StringUtils.hasText(toolName) && dangerousTools.contains(toolName);
    }

    /**
     * 勾选/取消勾选危险工具，并立即落盘。
     */
    public void setDangerous(String toolName, boolean dangerous) {
        if (dangerous) {
            dangerousTools.add(toolName);
        } else {
            dangerousTools.remove(toolName);
        }
        save();
    }

    /**
     * 优先读取已持久化的清单；文件不存在（首次启动）或读取失败时，
     * 使用 application.yaml 中的默认值并写入文件。
     */
    private void load(String defaults) {
        if (Files.isRegularFile(file)) {
            try {
                List<String> names = OBJECT_MAPPER.readValue(file.toFile(), new TypeReference<List<String>>() {
                });
                names.stream().filter(StringUtils::hasText).forEach(dangerousTools::add);
                log.info("加载危险工具配置：{} -> {}", file, dangerousTools);
                return;
            } catch (IOException e) {
                log.warn("读取危险工具配置失败，改用默认配置：{}", file, e);
            }
        }
        Arrays.stream(defaults.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .forEach(dangerousTools::add);
        save();
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            OBJECT_MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValue(file.toFile(), new ArrayList<>(dangerousTools));
            log.info("保存危险工具配置：{} -> {}", file, dangerousTools);
        } catch (IOException e) {
            throw new RuntimeException("写入危险工具配置失败：" + file, e);
        }
    }
}
