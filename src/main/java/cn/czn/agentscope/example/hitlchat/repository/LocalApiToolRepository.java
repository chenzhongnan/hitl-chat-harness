package cn.czn.agentscope.example.hitlchat.repository;

import cn.czn.agentscope.example.hitlchat.dto.LocalApiToolConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 本地 API 工具配置的 MySQL 存取。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class LocalApiToolRepository {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String COLUMNS = "id, name, description, method, url, category, params, enabled,"
            + " created_by, updated_by, created_at, last_run_at, last_status, last_message";

    private final JdbcTemplate jdbcTemplate;

    /**
     * 启动时为旧表补充 category 与执行统计列，保证按类别动态注入 token、列表可展示最近执行情况。
     */
    @PostConstruct
    public void migrate() {
        try {
            if (!columnExists("category")) {
                jdbcTemplate.execute("ALTER TABLE local_api_tool ADD COLUMN category VARCHAR(32) NULL"
                        + " COMMENT '认证类别，对应 auth_config.category' AFTER url");
                jdbcTemplate.update("UPDATE local_api_tool SET category = ? WHERE category IS NULL",
                        AuthConfigRepository.CATEGORY_YIXIANTONG);
                log.info("local_api_tool 已补充 category 列");
            }
        } catch (Exception e) {
            log.warn("local_api_tool 表结构迁移失败：{}", e.getMessage());
        }
        addColumnIfMissing("created_at", "ALTER TABLE local_api_tool ADD COLUMN created_at DATETIME NOT NULL"
                + " DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间'");
        addColumnIfMissing("last_run_at", "ALTER TABLE local_api_tool ADD COLUMN last_run_at DATETIME NULL"
                + " COMMENT '最近一次调用时间'");
        addColumnIfMissing("last_status", "ALTER TABLE local_api_tool ADD COLUMN last_status VARCHAR(16) NULL"
                + " COMMENT '最近一次调用状态'");
        addColumnIfMissing("last_message", "ALTER TABLE local_api_tool ADD COLUMN last_message VARCHAR(500) NULL"
                + " COMMENT '最近一次调用结果摘要'");
        addColumnIfMissing("created_by", "ALTER TABLE local_api_tool ADD COLUMN created_by VARCHAR(128) NOT NULL"
                + " DEFAULT '' COMMENT '创建人' AFTER enabled");
        addColumnIfMissing("updated_by", "ALTER TABLE local_api_tool ADD COLUMN updated_by VARCHAR(128) NOT NULL"
                + " DEFAULT '' COMMENT '修改人' AFTER created_by");
    }

    private void addColumnIfMissing(String column, String ddl) {
        try {
            if (!columnExists(column)) {
                jdbcTemplate.execute(ddl);
                log.info("local_api_tool 已补充 {} 列", column);
            }
        } catch (Exception e) {
            log.warn("local_api_tool 补充 {} 列失败：{}", column, e.getMessage());
        }
    }

    public List<LocalApiToolConfig> findAll() {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM local_api_tool ORDER BY id", this::mapRow);
    }

    /**
     * 指定创建人可见的本地 API 工具。
     */
    public List<LocalApiToolConfig> findAllByCreator(String creator) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM local_api_tool WHERE created_by = ? ORDER BY id",
                this::mapRow, creator);
    }

    public Optional<LocalApiToolConfig> findById(long id) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM local_api_tool WHERE id = ?", this::mapRow, id)
                .stream()
                .findFirst();
    }

    public Optional<LocalApiToolConfig> findByName(String name) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM local_api_tool WHERE name = ?", this::mapRow, name)
                .stream()
                .findFirst();
    }

    public long insert(LocalApiToolConfig config) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO local_api_tool (name, description, method, url, category, params, enabled,"
                            + " created_by, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, config.getName());
            statement.setString(2, config.getDescription());
            statement.setString(3, config.getMethod());
            statement.setString(4, config.getUrl());
            statement.setString(5, config.getCategory());
            statement.setString(6, toJson(config.getParams()));
            statement.setBoolean(7, !Boolean.FALSE.equals(config.getEnabled()));
            statement.setString(8, config.getCreatedBy());
            statement.setString(9, config.getUpdatedBy());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    public int update(LocalApiToolConfig config) {
        return jdbcTemplate.update(
                "UPDATE local_api_tool SET name = ?, description = ?, method = ?, url = ?, category = ?,"
                        + " params = ?, enabled = ?, updated_by = ? WHERE id = ?",
                statement -> {
                    statement.setString(1, config.getName());
                    statement.setString(2, config.getDescription());
                    statement.setString(3, config.getMethod());
                    statement.setString(4, config.getUrl());
                    statement.setString(5, config.getCategory());
                    statement.setString(6, toJson(config.getParams()));
                    statement.setBoolean(7, !Boolean.FALSE.equals(config.getEnabled()));
                    statement.setString(8, config.getUpdatedBy());
                    statement.setLong(9, config.getId());
                });
    }

    public int deleteById(long id) {
        return jdbcTemplate.update("DELETE FROM local_api_tool WHERE id = ?", id);
    }

    /**
     * 记录最近一次工具调用结果，供列表展示与时间段筛选。
     */
    public int updateLastRun(long id, String status, String message) {
        return jdbcTemplate.update(
                "UPDATE local_api_tool SET last_run_at = NOW(), last_status = ?, last_message = ? WHERE id = ?",
                status, message, id);
    }

    private LocalApiToolConfig mapRow(java.sql.ResultSet resultSet, int rowNum) throws java.sql.SQLException {
        LocalApiToolConfig config = new LocalApiToolConfig();
        config.setId(resultSet.getLong("id"));
        config.setName(resultSet.getString("name"));
        config.setDescription(resultSet.getString("description"));
        config.setMethod(resultSet.getString("method"));
        config.setUrl(resultSet.getString("url"));
        config.setCategory(resultSet.getString("category"));
        config.setParams(toParamList(resultSet.getString("params")));
        config.setEnabled(resultSet.getBoolean("enabled"));
        config.setCreatedBy(resultSet.getString("created_by"));
        config.setUpdatedBy(resultSet.getString("updated_by"));
        java.sql.Timestamp createdAt = resultSet.getTimestamp("created_at");
        config.setCreatedAt(createdAt == null ? null : createdAt.toLocalDateTime());
        java.sql.Timestamp lastRunAt = resultSet.getTimestamp("last_run_at");
        config.setLastRunAt(lastRunAt == null ? null : lastRunAt.toLocalDateTime());
        config.setLastStatus(resultSet.getString("last_status"));
        config.setLastMessage(resultSet.getString("last_message"));
        return config;
    }

    private boolean columnExists(String column) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'local_api_tool' AND COLUMN_NAME = ?",
                Integer.class, column);
        return count != null && count > 0;
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("本地 API 工具参数序列化失败：" + e.getMessage(), e);
        }
    }

    private List<LocalApiToolConfig.ApiParam> toParamList(String json) {
        if (!StringUtils.hasText(json)) {
            return new ArrayList<>();
        }
        try {
            return OBJECT_MAPPER.readValue(json,
                    new TypeReference<List<LocalApiToolConfig.ApiParam>>() {
                    });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
