package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository;
import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository.AuthConfig;
import cn.czn.agentscope.example.hitlchat.service.AuthTokenService;
import cn.czn.agentscope.example.hitlchat.service.McpService;
import cn.czn.agentscope.example.hitlchat.service.OwnershipMigration;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 认证配置接口，按“类别”维护多套 token。
 */
@RestController
@RequestMapping("/api/auth-config")
@RequiredArgsConstructor
public class AuthConfigController {

    private final AuthConfigRepository repository;

    private final AuthTokenService authTokenService;

    private final McpService mcpService;

    private final OwnershipMigration ownershipMigration;

    /**
     * 不传类别时返回当前用户可见的全部配置；传类别时只返回该类别的配置。
     * token 过期导致无法识别用户时返回全部记录，保证还能在弹窗中更新 token。
     */
    @GetMapping
    public Object get(@RequestParam(required = false) String category) {
        String user = UserContext.get();
        if (StringUtils.hasText(category)) {
            String actualCategory = AuthTokenService.normalizeCategory(category);
            return repository.findAllByCategory(actualCategory).stream()
                    .filter(config -> user == null || user.equals(config.createdBy()))
                    .findFirst()
                    .map(this::toView)
                    .orElse(toView(null));
        }
        List<Map<String, Object>> views = new ArrayList<>();
        List<AuthConfig> configs = user == null ? repository.findAll() : repository.findAllByCreator(user);
        for (AuthConfig config : configs) {
            views.add(toView(config));
        }
        return views;
    }

    @PutMapping
    public ResponseEntity<?> save(@RequestBody AuthConfigRequest request) {
        try {
            String user = UserContext.get();
            if (request.id() != null && user != null) {
                AuthConfig existing = repository.findById(request.id()).orElse(null);
                if (existing == null || !user.equals(existing.createdBy())) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Token 记录不存在，请刷新列表后重试"));
                }
            }
            String previousCategory = request.id() == null ? null
                    : repository.findById(request.id()).map(AuthConfig::category).orElse(null);
            AuthConfig config = authTokenService.saveToken(request.id(), request.category(), request.token());
            // 首次配置有效 token 后，把历史数据归属到该用户
            ownershipMigration.backfill();
            // 异步重连使用该 Token 的 MCP；编辑时若改了类别，新旧类别都刷新
            mcpService.refreshByCategory(previousCategory, config.category());
            return ResponseEntity.ok(toView(config));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    private Map<String, Object> toView(AuthConfig config) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", config == null ? null : config.id());
        view.put("category", config == null ? null : config.category());
        // 完整 token 供弹窗展示与手工维护
        String token = config == null ? null : config.token();
        view.put("token", token);
        view.put("tokenExpiresAt", AuthTokenService.jwtExpirationMillis(token));
        view.put("tokenStatus", tokenStatus(token));
        return view;
    }

    /**
     * Token 状态：EMPTY=未设置，EXPIRED=已过期，INVALID=存在但无法解析有效期，VALID=可用。
     */
    private static String tokenStatus(String token) {
        if (!StringUtils.hasText(token)) {
            return "EMPTY";
        }
        Long expiresAt = AuthTokenService.jwtExpirationMillis(token);
        if (expiresAt == null) {
            return "INVALID";
        }
        return expiresAt <= System.currentTimeMillis() ? "EXPIRED" : "VALID";
    }

    /**
     * 按类别删除 token 配置。
     */
    @DeleteMapping
    public ResponseEntity<?> delete(@RequestParam String category) {
        try {
            String actualCategory = AuthTokenService.normalizeCategory(category);
            String user = UserContext.get();
            if (user == null) {
                repository.deleteByCategoryAll(actualCategory);
            } else {
                repository.deleteByCategory(actualCategory, user);
            }
            mcpService.refreshByCategory(actualCategory);
            return ResponseEntity.ok(Map.of("category", actualCategory));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    public record AuthConfigRequest(Long id, String category, String token) {
    }
}
