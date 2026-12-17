package cn.czn.agentscope.example.hitlchat.repository;

import cn.czn.agentscope.example.hitlchat.dto.McpServer;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MCP 配置的 MySQL 存取。
 *
 * <p>args、env、query_params、enable_tools 以 JSON 文本存储，
 * 读取时反序列化为前端可直接使用的数组/对象。鉴权 token 不再随配置保存，
 * 由 category 在连接时从 auth_config 表动态获取。</p>
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class McpServerRepository {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String COLUMNS =
            "id, name, transport, command, args, env, url, category, query_params, enable_tools, enabled, retry_count,"
                    + " created_by, updated_by, created_at, last_run_at, last_status, last_message";

    private static final int DEFAULT_RETRY_COUNT = 3;

    private final JdbcTemplate jdbcTemplate;

    /**
     * 启动时为旧表补充 category、retry_count 以及执行统计列。
     */
    @PostConstruct
    public void migrate() {
        addColumnIfMissing("category", "ALTER TABLE mcp_server ADD COLUMN category VARCHAR(32) NULL"
                + " COMMENT '认证类别，对应 auth_config.category' AFTER url");
        addColumnIfMissing("retry_count", "ALTER TABLE mcp_server ADD COLUMN retry_count INT NOT NULL DEFAULT 3"
                + " COMMENT '连接失败重试次数' AFTER enabled");
        addColumnIfMissing("created_at", "ALTER TABLE mcp_server ADD COLUMN created_at DATETIME NOT NULL"
                + " DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间'");
        addColumnIfMissing("last_run_at", "ALTER TABLE mcp_server ADD COLUMN last_run_at DATETIME NULL"
                + " COMMENT '最近一次调用时间'");
        addColumnIfMissing("last_status", "ALTER TABLE mcp_server ADD COLUMN last_status VARCHAR(16) NULL"
                + " COMMENT '最近一次调用状态'");
        addColumnIfMissing("last_message", "ALTER TABLE mcp_server ADD COLUMN last_message VARCHAR(500) NULL"
                + " COMMENT '最近一次调用结果摘要'");
        addColumnIfMissing("created_by", "ALTER TABLE mcp_server ADD COLUMN created_by VARCHAR(128) NOT NULL"
                + " DEFAULT '' COMMENT '创建人' AFTER retry_count");
        addColumnIfMissing("updated_by", "ALTER TABLE mcp_server ADD COLUMN updated_by VARCHAR(128) NOT NULL"
                + " DEFAULT '' COMMENT '修改人' AFTER created_by");
    }

    private void addColumnIfMissing(String column, String ddl) {
        try {
            if (!columnExists(column)) {
                jdbcTemplate.execute(ddl);
                log.info("mcp_server 已补充 {} 列", column);
            }
        } catch (Exception e) {
            log.warn("mcp_server 补充 {} 列失败：{}", column, e.getMessage());
        }
    }

    public List<McpServer> findAll() {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM mcp_server ORDER BY id", this::mapRow);
    }

    /**
     * 指定创建人可见的 MCP 配置。
     */
    public List<McpServer> findAllByCreator(String creator) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM mcp_server WHERE created_by = ? ORDER BY id",
                this::mapRow, creator);
    }

    public Optional<McpServer> findById(long id) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM mcp_server WHERE id = ?", this::mapRow, id)
                .stream()
                .findFirst();
    }

    public Optional<McpServer> findByName(String name) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM mcp_server WHERE name = ?", this::mapRow, name)
                .stream()
                .findFirst();
    }

    /**
     * 新增 MCP 配置，返回数据库生成的主键。
     */
    public long insert(McpServer server) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO mcp_server (name, transport, command, args, env, url, category, query_params,"
                            + " enable_tools, enabled, retry_count, created_by, updated_by)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, server.getName());
            statement.setString(2, server.getTransport());
            statement.setString(3, server.getCommand());
            statement.setString(4, toJson(server.getArgs()));
            statement.setString(5, toJson(server.getEnv()));
            statement.setString(6, server.getUrl());
            statement.setString(7, server.getCategory());
            statement.setString(8, toJson(server.getQueryParams()));
            statement.setString(9, toJson(server.getEnableTools()));
            statement.setBoolean(10, !Boolean.FALSE.equals(server.getEnabled()));
            statement.setInt(11, retryCount(server));
            statement.setString(12, server.getCreatedBy());
            statement.setString(13, server.getUpdatedBy());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    public int deleteById(long id) {
        return jdbcTemplate.update("DELETE FROM mcp_server WHERE id = ?", id);
    }

    /**
     * 记录最近一次工具调用结果，供列表展示与时间段筛选。
     */
    public int updateLastRun(long id, String status, String message) {
        return jdbcTemplate.update(
                "UPDATE mcp_server SET last_run_at = NOW(), last_status = ?, last_message = ? WHERE id = ?",
                status, message, id);
    }

    /**
     * 更新 MCP 配置。
     */
    public int update(McpServer server) {
        return jdbcTemplate.update(
                "UPDATE mcp_server SET name = ?, transport = ?, command = ?, args = ?, env = ?, url = ?,"
                        + " category = ?, query_params = ?, enable_tools = ?, enabled = ?, retry_count = ?,"
                        + " updated_by = ? WHERE id = ?",
                statement -> {
                    statement.setString(1, server.getName());
                    statement.setString(2, server.getTransport());
                    statement.setString(3, server.getCommand());
                    statement.setString(4, toJson(server.getArgs()));
                    statement.setString(5, toJson(server.getEnv()));
                    statement.setString(6, server.getUrl());
                    statement.setString(7, server.getCategory());
                    statement.setString(8, toJson(server.getQueryParams()));
                    statement.setString(9, toJson(server.getEnableTools()));
                    statement.setBoolean(10, !Boolean.FALSE.equals(server.getEnabled()));
                    statement.setInt(11, retryCount(server));
                    statement.setString(12, server.getUpdatedBy());
                    statement.setLong(13, server.getId());
                });
    }

    private McpServer mapRow(java.sql.ResultSet resultSet, int rowNum) throws java.sql.SQLException {
        McpServer server = new McpServer();
        server.setId(resultSet.getLong("id"));
        server.setName(resultSet.getString("name"));
        server.setTransport(resultSet.getString("transport"));
        server.setCommand(resultSet.getString("command"));
        server.setArgs(toStringList(resultSet.getString("args")));
        server.setEnv(toStringMap(resultSet.getString("env")));
        server.setUrl(resultSet.getString("url"));
        server.setCategory(resultSet.getString("category"));
        server.setQueryParams(toStringMap(resultSet.getString("query_params")));
        server.setEnableTools(toStringList(resultSet.getString("enable_tools")));
        server.setEnabled(resultSet.getBoolean("enabled"));
        server.setRetryCount(resultSet.getInt("retry_count"));
        server.setCreatedBy(resultSet.getString("created_by"));
        server.setUpdatedBy(resultSet.getString("updated_by"));
        server.setCreatedAt(toLocalDateTime(resultSet.getTimestamp("created_at")));
        server.setLastRunAt(toLocalDateTime(resultSet.getTimestamp("last_run_at")));
        server.setLastStatus(resultSet.getString("last_status"));
        server.setLastMessage(resultSet.getString("last_message"));
        return server;
    }

    private java.time.LocalDateTime toLocalDateTime(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private int retryCount(McpServer server) {
        return server.getRetryCount() == null ? DEFAULT_RETRY_COUNT : server.getRetryCount();
    }

    private boolean columnExists(String column) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'mcp_server' AND COLUMN_NAME = ?",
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
            throw new IllegalArgumentException("MCP 参数序列化失败：" + e.getMessage(), e);
        }
    }

    private List<String> toStringList(String json) {
        if (!StringUtils.hasText(json)) {
            return new ArrayList<>();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Map<String, String> toStringMap(String json) {
        if (!StringUtils.hasText(json)) {
            return new LinkedHashMap<>();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, String>>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
