package cn.czn.agentscope.example.hitlchat.repository;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 认证配置的 MySQL 存取。
 *
 * <p>按“类别”分行保存 token，每个类别独立维护；token 由前端手工填写。</p>
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class AuthConfigRepository {

    /** 一线通类别：宽表等业务接口使用 */
    public static final String CATEGORY_YIXIANTONG = "一线通";

    /** 其它类别 */
    public static final String CATEGORY_OTHER = "其它";

    public static final List<String> CATEGORIES = List.of(CATEGORY_YIXIANTONG, CATEGORY_OTHER);

    private static final String COLUMNS = "id, category, token, updated_at";

    private final JdbcTemplate jdbcTemplate;

    /**
     * 启动时确保表存在，并兼容旧表补充 category 列。
     */
    @PostConstruct
    public void initTable() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS auth_config ("
                    + " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',"
                    + " category VARCHAR(32) NOT NULL COMMENT '类别',"
                    + " token TEXT NULL COMMENT '鉴权 token（手工维护）',"
                    + " updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP"
                    + " ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + " PRIMARY KEY (id),"
                    + " UNIQUE KEY uk_auth_config_category (category)"
                    + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '认证配置'");
            migrate();
        } catch (Exception e) {
            log.warn("认证配置表不可用，请先执行 docs/mcp-mysql.sql 中的 auth_config 建表语句：{}",
                    e.getMessage());
        }
    }

    /**
     * 兼容旧表：补充 category 列、唯一索引与自增主键。
     */
    private void migrate() {
        Integer hasCategory = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                        + " AND table_name = 'auth_config' AND column_name = 'category'", Integer.class);
        if (hasCategory == null || hasCategory == 0) {
            jdbcTemplate.execute("ALTER TABLE auth_config ADD COLUMN category VARCHAR(32) NOT NULL"
                    + " DEFAULT '一线通' COMMENT '类别' AFTER id");
            jdbcTemplate.execute("ALTER TABLE auth_config ADD UNIQUE KEY uk_auth_config_category (category)");
            log.info("认证配置表已补充 category 字段");
        }
        String extra = jdbcTemplate.queryForObject(
                "SELECT EXTRA FROM information_schema.columns WHERE table_schema = DATABASE()"
                        + " AND table_name = 'auth_config' AND column_name = 'id'", String.class);
        if (extra == null || !extra.toLowerCase().contains("auto_increment")) {
            jdbcTemplate.execute("ALTER TABLE auth_config MODIFY id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT");
            log.info("认证配置表主键已改为自增");
        }
    }

    public List<AuthConfig> findAll() {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM auth_config ORDER BY id", this::mapRow);
    }

    public Optional<AuthConfig> findByCategory(String category) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM auth_config WHERE category = ?", this::mapRow, category)
                .stream()
                .findFirst();
    }

    public Optional<AuthConfig> findById(Long id) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM auth_config WHERE id = ?", this::mapRow, id)
                .stream()
                .findFirst();
    }

    /**
     * 保存指定类别的 token，不存在时新增该类别。
     */
    public void upsertToken(String category, String token) {
        jdbcTemplate.update("INSERT INTO auth_config (category, token) VALUES (?, ?)"
                + " ON DUPLICATE KEY UPDATE token = VALUES(token)", category, token);
    }

    public int deleteByCategory(String category) {
        return jdbcTemplate.update("DELETE FROM auth_config WHERE category = ?", category);
    }

    /**
     * 按主键更新类别与 token，支持编辑时修改类别。
     */
    public int updateToken(Long id, String category, String token) {
        return jdbcTemplate.update("UPDATE auth_config SET category = ?, token = ? WHERE id = ?",
                category, token, id);
    }

    private AuthConfig mapRow(ResultSet resultSet, int rowNum) throws SQLException {
        return new AuthConfig(
                resultSet.getLong("id"),
                resultSet.getString("category"),
                resultSet.getString("token"),
                resultSet.getObject("updated_at", LocalDateTime.class));
    }

    /**
     * 单个类别的认证配置。
     */
    public record AuthConfig(Long id, String category, String token, LocalDateTime updatedAt) {
    }
}
