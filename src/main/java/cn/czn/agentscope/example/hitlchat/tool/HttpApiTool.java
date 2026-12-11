package cn.czn.agentscope.example.hitlchat.tool;

import cn.czn.agentscope.example.hitlchat.dto.LocalApiToolConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 根据 {@link LocalApiToolConfig} 动态生成的本地 API 调用工具。
 *
 * <p>参数 schema 直接由配置生成，大模型据此决定是否调用以及如何提取参数。
 * 鉴权 token 不保存在配置里，每次请求前按配置的类别从 auth_config 表动态获取。</p>
 */
@Slf4j
public class HttpApiTool implements AgentTool {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final int MAX_RESULT_LENGTH = 20000;

    private final LocalApiToolConfig config;

    private final Map<String, Object> parameters;

    private final boolean readOnly;

    /**
     * 按类别取 token 的回调；未配置类别或取不到时返回 null
     */
    private final Function<String, String> tokenProvider;

    public HttpApiTool(LocalApiToolConfig config, Function<String, String> tokenProvider) {
        this.config = config;
        this.parameters = buildParameters(config.getParams());
        this.readOnly = "GET".equalsIgnoreCase(config.getMethod());
        this.tokenProvider = tokenProvider;
    }

    @Override
    public String getName() {
        return config.getName();
    }

    @Override
    public String getDescription() {
        return config.getDescription();
    }

    @Override
    public Map<String, Object> getParameters() {
        return parameters;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Map<String, Object> input = param.getInput() == null ? Map.of() : param.getInput();
        return Mono.fromCallable(() -> execute(input))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.warn("本地 API 工具 [{}] 调用失败", config.getName(), e);
                    return Mono.just(ToolResultBlock.error("本地 API 调用失败：" + e.getMessage()));
                });
    }

    private ToolResultBlock execute(Map<String, Object> input) throws Exception {
        String url = config.getUrl();
        StringBuilder query = new StringBuilder();
        Map<String, Object> body = new LinkedHashMap<>();

        for (LocalApiToolConfig.ApiParam definition : config.getParams()) {
            Object rawValue = input.get(definition.getName());
            if (rawValue == null || String.valueOf(rawValue).isBlank()) {
                continue;
            }
            String location = definition.getIn() == null ? "query" : definition.getIn();
            switch (location) {
                case "path" -> url = url.replace("{" + definition.getName() + "}",
                        encodePath(String.valueOf(rawValue)));
                case "body" -> body.put(definition.getName(), rawValue);
                default -> {
                    if (!query.isEmpty()) {
                        query.append('&');
                    }
                    query.append(encode(String.valueOf(definition.getName())))
                            .append('=')
                            .append(encode(String.valueOf(rawValue)));
                }
            }
        }
        if (!query.isEmpty()) {
            url = url + (url.contains("?") ? "&" : "?") + query;
        }

        String method = config.getMethod() == null ? "GET" : config.getMethod().toUpperCase();
        String token = currentToken();
        String category = config.getCategory();
        if (category != null && !category.isBlank() && (token == null || token.isBlank())) {
            return ToolResultBlock.error("类别[" + category
                    + "]的 Token 未配置或已过期，请在“管理token”中更新后重试");
        }
        HttpResponse<String> response = send(url, method, body, token);
        String result = response.body() == null ? "" : response.body();
        if (result.length() > MAX_RESULT_LENGTH) {
            result = result.substring(0, MAX_RESULT_LENGTH) + "\n...(接口返回过长，已截断)";
        }
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            return ToolResultBlock.text(result.isEmpty() ? "（接口返回空内容）" : result);
        }
        return ToolResultBlock.error("本地 API 返回 HTTP " + response.statusCode() + "：" + result);
    }

    /**
     * 每次请求前按类别动态获取 token，保证 token 更新后立即生效。
     */    private String currentToken() {
        return tokenProvider == null ? null : tokenProvider.apply(config.getCategory());
    }

    private HttpResponse<String> send(String url, String method, Map<String, Object> body, String token)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT);
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body.isEmpty()) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(
                    OBJECT_MAPPER.writeValueAsString(body), StandardCharsets.UTF_8));
        }
        return HTTP_CLIENT.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private Map<String, Object> buildParameters(List<LocalApiToolConfig.ApiParam> definitions) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (LocalApiToolConfig.ApiParam definition : definitions) {
            Map<String, Object> property = new LinkedHashMap<>();
            property.put("type", definition.getType() == null ? "string" : definition.getType());
            if (definition.getDescription() != null && !definition.getDescription().isBlank()) {
                property.put("description", definition.getDescription());
            }
            properties.put(definition.getName(), property);
            if (Boolean.TRUE.equals(definition.getRequired())) {
                required.add(definition.getName());
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String encodePath(String value) {
        return encode(value).replace("+", "%20");
    }
}
