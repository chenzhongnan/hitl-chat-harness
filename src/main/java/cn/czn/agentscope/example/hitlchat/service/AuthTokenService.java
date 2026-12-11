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
import java.util.Optional;

/**
 * 认证 token 管理。
 *
 * <p>token 由前端按类别手工维护并保存在 auth_config 表；
 * 使用方在需要时再按类别读取，不随方法参数传递。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthTokenService {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final AuthConfigRepository repository;

    /**
     * 返回指定类别可用的 token；未配置或已过期时返回空。
     */
    public Optional<String> validToken(String category) {
        try {
            Optional<String> token = repository.findByCategory(category)
                    .map(AuthConfig::token)
                    .filter(StringUtils::hasText);
            if (token.isEmpty()) {
                return Optional.empty();
            }
            Long expiresAt = jwtExpirationMillis(token.get());
            if (expiresAt != null && expiresAt <= System.currentTimeMillis()) {
                log.warn("类别[{}]的 Token 已于 {} 过期，请在“管理token”中更新",
                        category, java.time.Instant.ofEpochMilli(expiresAt));
                return Optional.empty();
            }
            return token;
        } catch (Exception e) {
            log.warn("读取类别[{}]的 token 失败：{}", category, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 保存指定类别手工维护的 token；传入 id 表示编辑已有记录，可同时修改类别。
     */
    public AuthConfig saveToken(Long id, String category, String token) {
        String actualCategory = normalizeCategory(category);
        if (!StringUtils.hasText(token)) {
            throw new IllegalArgumentException("Token 不能为空");
        }
        try {
            if (id == null) {
                repository.upsertToken(actualCategory, token.trim());
            } else if (repository.updateToken(id, actualCategory, token.trim()) == 0) {
                throw new IllegalArgumentException("Token 记录不存在，请刷新列表后重试");
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("类别[" + actualCategory + "]已存在，请选择其它类别");
        }
        log.info("类别[{}]的 Token 已保存", actualCategory);
        return repository.findByCategory(actualCategory)
                .orElseThrow(() -> new IllegalStateException("Token 保存失败"));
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
     * 解析 JWT 的 exp（毫秒）；不是 JWT 或解析失败返回 null，仅用于前端展示过期时间。
     */
    public static Long jwtExpirationMillis(String token) {
        if (!StringUtils.hasText(token)) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        try {
            String payload = new String(java.util.Base64.getUrlDecoder().decode(parts[1]),
                    StandardCharsets.UTF_8);
            JsonNode exp = OBJECT_MAPPER.readTree(payload).get("exp");
            return exp == null || !exp.canConvertToLong() ? null : exp.asLong() * 1000;
        } catch (Exception e) {
            return null;
        }
    }
}
