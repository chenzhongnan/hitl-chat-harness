package cn.czn.agentscope.example.hitlchat.tool;

import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository;
import cn.czn.agentscope.example.hitlchat.service.AuthTokenService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;

/**
 * query-statistics 车辆宽表客户端。
 *
 * <p>直接请求 {@code truck-wide.base-url} 配置的完整接口地址（即 TRUCK_WIDE_BASE_URL），
 * 代码中不再拼接路径；鉴权只使用 auth_config 表中“一线通”类别的 token。</p>
 */
@Slf4j
public class TruckWideClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };

    /** 宽表接口固定使用“一线通”类别 */
    private static final String TOKEN_CATEGORY = AuthConfigRepository.CATEGORY_YIXIANTONG;

    private final RestClient client;
    private final String queryUrl;
    private final AuthTokenService authTokenService;

    public TruckWideClient(RestClient.Builder builder, String baseUrl, AuthTokenService authTokenService) {
        this.client = builder.build();
        this.queryUrl = baseUrl;
        this.authTokenService = authTokenService;
    }

    /**
     * 调用宽表统一查询接口。
     *
     * @param body TruckWideQueryDTO 对应的 map（type/ident/filters/date_range/...）
     * @return 响应 {code, msg, data}；调用异常时返回 {code: -1, msg: 错误描述}
     */
    public Map<String, Object> query(Map<String, Object> body) {
        if (queryUrl == null || queryUrl.isBlank()) {
            return Map.of("code", -1, "msg", "未配置 truck-wide.base-url");
        }
        String token = currentToken();
        if (token == null) {
            return Map.of("code", -1,
                    "msg", "类别“" + TOKEN_CATEGORY + "”的 Token 未配置或已过期，请在“管理token”中更新后重试");
        }
        try {
            Map<String, Object> resp = send(token, body);
            return resp == null ? Map.of("code", -1, "msg", "宽表服务返回空") : resp;
        } catch (Exception e) {
            log.error("[TruckWide] 查询失败: {}", e.getMessage());
            return Map.of("code", -1, "msg", "宽表服务调用失败: " + e.getMessage());
        }
    }

    /**
     * 每次请求动态取“一线通”类别的 token；未配置时返回空，由上游自行判断。
     */
    private String currentToken() {
        Optional<String> token = authTokenService.validToken(TOKEN_CATEGORY);
        return token.orElse(null);
    }

    private Map<String, Object> send(String token, Map<String, Object> body) {
        return client.post()
                .uri(queryUrl)
                .headers(headers -> {
                    if (token != null && !token.isBlank()) {
                        headers.setBearerAuth(token);
                    }
                })
                .body(body)
                .retrieve()
                .body(MAP_TYPE);
    }
}
