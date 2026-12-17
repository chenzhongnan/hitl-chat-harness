package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.dto.LocalApiToolConfig;
import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository;
import cn.czn.agentscope.example.hitlchat.repository.LocalApiToolRepository;
import cn.czn.agentscope.example.hitlchat.tool.HttpApiTool;
import io.agentscope.core.tool.Toolkit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 本地 API 工具的配置管理与运行时注册。
 *
 * <p>启动时把启用的配置注册为 Agent 工具；新增、修改、删除后同步更新 Toolkit。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocalApiToolService implements ApplicationRunner {

    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

    private static final Set<String> PARAM_TYPES = Set.of("string", "integer", "number", "boolean");

    private static final Set<String> PARAM_LOCATIONS = Set.of("query", "body", "path");

    private final LocalApiToolRepository repository;

    private final Toolkit toolkit;

    private final AuthTokenService authTokenService;

    /** 已注册到 Toolkit 的工具名 */
    private final Set<String> registeredNames = ConcurrentHashMap.newKeySet();

    @Override
    public void run(ApplicationArguments args) {
        List<LocalApiToolConfig> configs;
        try {
            configs = repository.findAll();
        } catch (Exception e) {
            log.warn("本地 API 工具表不可用，请先执行 docs/mcp-mysql.sql 中的 local_api_tool 建表语句：{}",
                    errorMessage(e));
            return;
        }
        for (LocalApiToolConfig config : configs) {
            if (Boolean.FALSE.equals(config.getEnabled())) {
                continue;
            }
            try {
                register(config);
            } catch (Exception e) {
                log.warn("本地 API 工具 [{}] 启动注册失败：{}", config.getName(), errorMessage(e));
                log.debug("本地 API 工具注册失败详情", e);
            }
        }
    }

    public List<LocalApiToolConfig> list(String creator) {
        return repository.findAllByCreator(creator);
    }

    public synchronized LocalApiToolConfig add(LocalApiToolConfig config, String creator) {
        normalize(config);
        validate(config);
        config.setCreatedBy(creator);
        config.setUpdatedBy(creator);
        if (repository.findByName(config.getName()).isPresent()) {
            throw new IllegalArgumentException("工具名称已存在：" + config.getName());
        }
        long id = repository.insert(config);
        config.setId(id);
        if (!Boolean.FALSE.equals(config.getEnabled())) {
            try {
                register(config);
            } catch (RuntimeException e) {
                repository.deleteById(id);
                throw new IllegalStateException("API 工具注册失败：" + errorMessage(e), e);
            }
        }
        log.info("本地 API 工具 [{}] 已添加", config.getName());
        return config;
    }

    public synchronized LocalApiToolConfig update(long id, LocalApiToolConfig config, String creator) {
        LocalApiToolConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("API 工具不存在：" + id));
        if (!creator.equals(existing.getCreatedBy())) {
            throw new IllegalArgumentException("API 工具不存在：" + id);
        }
        normalize(config);
        validate(config);
        config.setId(id);
        config.setCreatedBy(existing.getCreatedBy());
        config.setUpdatedBy(creator);
        repository.findByName(config.getName())
                .filter(other -> !other.getId().equals(id))
                .ifPresent(other -> {
                    throw new IllegalArgumentException("工具名称已存在：" + config.getName());
                });

        boolean wasRegistered = registeredNames.contains(existing.getName());
        if (wasRegistered) {
            unregister(existing);
        }

        boolean registeredNew = false;
        if (!Boolean.FALSE.equals(config.getEnabled())) {
            try {
                register(config);
                registeredNew = true;
            } catch (RuntimeException e) {
                restoreRegistration(existing, wasRegistered);
                throw new IllegalStateException("API 工具更新失败：" + errorMessage(e), e);
            }
        }

        try {
            if (repository.update(config) == 0) {
                throw new IllegalStateException("API 工具不存在：" + id);
            }
        } catch (RuntimeException e) {
            if (registeredNew) {
                unregister(config);
            }
            restoreRegistration(existing, wasRegistered);
            throw e;
        }

        log.info("本地 API 工具 [{}] 已更新，启用：{}", config.getName(), config.getEnabled());
        return config;
    }

    public synchronized void delete(long id, String creator) {
        LocalApiToolConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("API 工具不存在：" + id));
        if (!creator.equals(existing.getCreatedBy())) {
            throw new IllegalArgumentException("API 工具不存在：" + id);
        }
        boolean wasRegistered = registeredNames.contains(existing.getName());
        if (wasRegistered) {
            unregister(existing);
        }
        try {
            repository.deleteById(id);
        } catch (RuntimeException e) {
            restoreRegistration(existing, wasRegistered);
            throw e;
        }
        log.info("本地 API 工具 [{}] 已删除", existing.getName());
    }

    /**
     * 按类别从 auth_config 取 token；未配置类别或取不到时返回 null。
     */
    private String tokenFor(String category) {
        if (!StringUtils.hasText(category)) {
            return null;
        }
        return authTokenService.validToken(category).orElse(null);
    }

    private void register(LocalApiToolConfig config) {
        if (toolkit.getTool(config.getName()) != null) {
            throw new IllegalStateException("工具名称已被占用：" + config.getName());
        }
        toolkit.registerAgentTool(new HttpApiTool(config, this::tokenFor));
        registeredNames.add(config.getName());
    }

    private void unregister(LocalApiToolConfig config) {
        if (registeredNames.remove(config.getName())) {
            toolkit.removeTool(config.getName());
        }
    }

    private void restoreRegistration(LocalApiToolConfig config, boolean wasRegistered) {
        if (!wasRegistered) {
            return;
        }
        try {
            register(config);
        } catch (Exception e) {
            log.warn("恢复本地 API 工具 [{}] 失败：{}", config.getName(), errorMessage(e));
        }
    }

    private void normalize(LocalApiToolConfig config) {
        config.setName(config.getName() == null ? null : config.getName().trim());
        config.setDescription(config.getDescription() == null ? null : config.getDescription().trim());
        config.setMethod(config.getMethod() == null ? "GET" : config.getMethod().trim().toUpperCase(Locale.ROOT));
        config.setUrl(config.getUrl() == null ? null : config.getUrl().trim());
        // 类别为空表示该接口不需要认证
        config.setCategory(StringUtils.hasText(config.getCategory()) ? config.getCategory().trim() : null);
        if (config.getParams() == null) {
            config.setParams(new java.util.ArrayList<>());
        }
        if (config.getEnabled() == null) {
            config.setEnabled(true);
        }
        for (LocalApiToolConfig.ApiParam param : config.getParams()) {
            param.setName(param.getName() == null ? null : param.getName().trim());
            param.setType(param.getType() == null ? "string" : param.getType().trim().toLowerCase(Locale.ROOT));
            param.setIn(param.getIn() == null ? "query" : param.getIn().trim().toLowerCase(Locale.ROOT));
            param.setDescription(param.getDescription() == null ? null : param.getDescription().trim());
            if (param.getRequired() == null) {
                param.setRequired(false);
            }
        }
    }

    private void validate(LocalApiToolConfig config) {
        if (!StringUtils.hasText(config.getName()) || !NAME_PATTERN.matcher(config.getName()).matches()) {
            throw new IllegalArgumentException("工具名称需为字母、数字或下划线，且以字母或下划线开头，最长 64 个字符");
        }
        if (!StringUtils.hasText(config.getDescription())) {
            throw new IllegalArgumentException("工具描述不能为空");
        }
        if (config.getDescription().length() > 2000) {
            throw new IllegalArgumentException("工具描述不能超过 2000 个字符");
        }
        if (!METHODS.contains(config.getMethod())) {
            throw new IllegalArgumentException("请求方法仅支持：" + String.join(", ", METHODS));
        }
        if (!StringUtils.hasText(config.getUrl()) || config.getUrl().length() > 1024
                || !(config.getUrl().startsWith("http://") || config.getUrl().startsWith("https://"))) {
            throw new IllegalArgumentException("接口地址必须以 http:// 或 https:// 开头，且不超过 1024 个字符");
        }
        if (StringUtils.hasText(config.getCategory())
                && !AuthConfigRepository.CATEGORIES.contains(config.getCategory())) {
            throw new IllegalArgumentException("类别仅支持：" + String.join("、", AuthConfigRepository.CATEGORIES));
        }

        Set<String> names = new java.util.HashSet<>();
        boolean bodyParam = false;
        for (LocalApiToolConfig.ApiParam param : config.getParams()) {
            if (!StringUtils.hasText(param.getName()) || !NAME_PATTERN.matcher(param.getName()).matches()) {
                throw new IllegalArgumentException("参数名称需为字母、数字或下划线，且以字母或下划线开头");
            }
            if (!names.add(param.getName())) {
                throw new IllegalArgumentException("参数名称重复：" + param.getName());
            }
            if (!PARAM_TYPES.contains(param.getType())) {
                throw new IllegalArgumentException("参数类型仅支持：" + String.join(", ", PARAM_TYPES));
            }
            if (!PARAM_LOCATIONS.contains(param.getIn())) {
                throw new IllegalArgumentException("参数位置仅支持：" + String.join(", ", PARAM_LOCATIONS));
            }
            if ("path".equals(param.getIn()) && !config.getUrl().contains("{" + param.getName() + "}")) {
                throw new IllegalArgumentException("路径参数 " + param.getName() + " 需要在接口地址中以 {"
                        + param.getName() + "} 占位");
            }
            if ("body".equals(param.getIn())) {
                bodyParam = true;
            }
        }
        if (bodyParam && "GET".equals(config.getMethod())) {
            throw new IllegalArgumentException("GET 请求不支持 body 参数");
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
