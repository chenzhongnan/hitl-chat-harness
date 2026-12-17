package cn.czn.agentscope.example.hitlchat.service;

import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository;
import cn.czn.agentscope.example.hitlchat.repository.AuthConfigRepository.AuthConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 认证 token 管理。
 *
 * <p>token 由前端按类别手工维护并保存在 auth_config 表；
 * 使用方在需要时再按类别读取，不随方法参数传递。</p>
 *
 * <p>系统没有独立登录态，当前用户取「一线通」类别中最新且有效（未过期、含 user_name）的 token。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthTokenService {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final AuthConfigRepository repository;

    /**
     * token 状态：未配置、无法解析、已过期、有效。
     */
    public enum TokenStatus {
        EMPTY, INVALID, EXPIRED, VALID
    }

    /**
     * token 解析结果；userName 在过期时也可能有值，便于保存时归属创建人。
     */
    public record TokenInfo(String userName, Long expiresAt, TokenStatus status) {
        public boolean valid() {
            return status == TokenStatus.VALID;
        }
    }

    /**
     * 当前登录用户：取「一线通」类别中最新且有效的 token 的 user_name；没有则返回空。
     */
    public Optional<String> activeUserName() {
        try {
            List<AuthConfig> configs = new ArrayList<>(repository.findAll());
            configs.sort(Comparator.comparing(AuthConfig::updatedAt,
                    Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
            for (AuthConfig config : configs) {
                if (!AuthConfigRepository.CATEGORY_YIXIANTONG.equals(config.category())) {
                    continue;
                }
                TokenInfo info = inspect(config.token());
                if (info.valid()) {
                    return Optional.of(info.userName());
                }
            }
        } catch (Exception e) {
            log.warn("解析当前用户失败：{}", e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * 返回指定类别可用的 token；未配置或已过期时返回空。
     * 配置了多个用户时优先返回当前用户自己的 token。
     */
    public Optional<String> validToken(String category) {
        try {
            String activeUser = activeUserName().orElse(null);
            List<AuthConfig> configs = repository.findAllByCategory(category);
            for (AuthConfig config : configs) {
                if (activeUser != null && activeUser.equals(config.createdBy())
                        && usable(config.token())) {
                    return Optional.of(config.token());
                }
            }
            for (AuthConfig config : configs) {
                if (usable(config.token())) {
                    return Optional.of(config.token());
                }
            }
            if (!configs.isEmpty()) {
                log.warn("类别[{}]的 Token 已过期或无效，请在“管理token”中更新", category);
            }
            return Optional.empty();
        } catch (Exception e) {
            log.warn("读取类别[{}]的 token 失败：{}", category, e.getMessage());
            return Optional.empty();
        }
    }

    private boolean usable(String token) {
        if (!StringUtils.hasText(token)) {
            return false;
        }
        Long expiresAt = jwtExpirationMillis(token);
        return expiresAt == null || expiresAt > System.currentTimeMillis();
    }

    /**
     * 保存指定类别手工维护的 token；传入 id 表示编辑已有记录，可同时修改类别。
     */
    public AuthConfig saveToken(Long id, String category, String token) {
        String actualCategory = normalizeCategory(category);
        if (!StringUtils.hasText(token)) {
            throw new IllegalArgumentException("Token 不能为空");
        }
        String value = token.trim();
        TokenInfo info = inspect(value);
        if (info.status() == TokenStatus.INVALID) {
            throw new IllegalArgumentException("Token 格式无效，请粘贴完整的 JWT（应为三段，以点号分隔）");
        }
        try {
            if (id == null) {
                String creator = creatorFor(value);
                repository.upsertToken(actualCategory, value, creator);
            } else {
                AuthConfig existing = repository.findById(id)
                        .orElseThrow(() -> new IllegalArgumentException("Token 记录不存在，请刷新列表后重试"));
                String creator = StringUtils.hasText(existing.createdBy())
                        ? existing.createdBy() : creatorFor(value);
                if (repository.updateToken(id, actualCategory, value, creator, creatorFor(value)) == 0) {
                    throw new IllegalArgumentException("Token 记录不存在，请刷新列表后重试");
                }
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("类别[" + actualCategory + "]已存在，请选择其它类别");
        }
        log.info("类别[{}]的 Token 已保存", actualCategory);
        return repository.findAllByCategory(actualCategory).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Token 保存失败"));
    }

    /**
     * 保存时的创建人：优先取新 token 中的 user_name，其次取当前有效用户。
     */
    private String creatorFor(String token) {
        TokenInfo info = inspect(token);
        if (StringUtils.hasText(info.userName())) {
            return info.userName();
        }
        return activeUserName().orElse("");
    }

    /**
     * 校验并返回类别名称，未填写时默认“一线通”。
     */
    public static String normalizeCategory(String category) {
        String value = category == null ? "" : category.trim();
        if (!StringUtils.hasText(value)) {
            return AuthConfigRepository.CATEGORY_YIXIANTONG;
        }
        if (!AuthConfigRepository.CATEGORIES.contains(value)) {
            throw new IllegalArgumentException("类别仅支持：" + String.join("、", AuthConfigRepository.CATEGORIES));
        }
        return value;
    }

    /**
     * 解析 JWT：读取 user_name 与 exp，并判定状态。
     * 不校验签名（上游未提供密钥），只用于本系统的身份与过期判断。
     */
    public static TokenInfo inspect(String token) {
        if (!StringUtils.hasText(token)) {
            return new TokenInfo(null, null, TokenStatus.EMPTY);
        }
        String[] parts = token.trim().split("\\.");
        if (parts.length != 3) {
            return new TokenInfo(null, null, TokenStatus.INVALID);
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            JsonNode node = OBJECT_MAPPER.readTree(payload);
            JsonNode exp = node.get("exp");
            Long expiresAt = exp == null || !exp.canConvertToLong() ? null : exp.asLong() * 1000;
            JsonNode nameNode = node.has("user_name") ? node.get("user_name") : node.get("username");
            String userName = nameNode != null && nameNode.isTextual() ? nameNode.asText().trim() : null;
            if (expiresAt == null) {
                return new TokenInfo(userName, null, TokenStatus.INVALID);
            }
            if (expiresAt <= System.currentTimeMillis()) {
                return new TokenInfo(userName, expiresAt, TokenStatus.EXPIRED);
            }
            if (!StringUtils.hasText(userName)) {
                return new TokenInfo(null, expiresAt, TokenStatus.INVALID);
            }
            return new TokenInfo(userName, expiresAt, TokenStatus.VALID);
        } catch (Exception e) {
            return new TokenInfo(null, null, TokenStatus.INVALID);
        }
    }

    /**
     * 解析 JWT 的 exp（毫秒）；不是 JWT 或解析失败返回 null，仅用于前端展示过期时间。
     */
    public static Long jwtExpirationMillis(String token) {
        return inspect(token).expiresAt();
    }
}
