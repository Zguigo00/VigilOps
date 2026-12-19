package org.example.mcp.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.mcp.config.McpServerProperties;
import org.example.mcp.security.ReadOnlySqlGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * MCP 外部工具 3：关系型数据库只读诊断工具（同时兼容 PostgreSQL 与 MySQL 方言 + 严格只读 SQL 守卫）
 */
@Component
public class DatabaseMcpTool {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseMcpTool.class);

    private final McpServerProperties props;
    private final ReadOnlySqlGuard sqlGuard;
    private final ObjectMapper mapper = new ObjectMapper();

    public DatabaseMcpTool(McpServerProperties props, ReadOnlySqlGuard sqlGuard) {
        this.props = props;
        this.sqlGuard = sqlGuard;
    }

    @Tool(description = "Inspect database connection pool usage, active sessions, long transactions, and lock waits. Supports both PostgreSQL (default for Rust approval system) and MySQL.")
    public String inspectDatabaseHealth() {
        String mode = props.getDb().getMode();
        String dialect = normalizeDialect(props.getDb().getDialect());
        try {
            if ("jdbc".equalsIgnoreCase(mode)) {
                return inspectJdbcHealth(dialect);
            }
            return toJson(true, "mock", buildMockHealth(dialect),
                    "获取 " + dialect + " 数据库健康诊断快照成功", null);
        } catch (Exception e) {
            logger.error("inspectDatabaseHealth failed", e);
            return toJson(false, mode, null, "数据库健康检查失败", e.getMessage());
        }
    }

    @Tool(description = "Query currently running slow SQL statements exceeding minDurationSec seconds (default 2s, limit 10).")
    public String querySlowQueries(
            @ToolParam(description = "Minimum query duration in seconds, default 2") Integer minDurationSec,
            @ToolParam(description = "Maximum rows to return, default 10, max 50") Integer limit) {
        int minSec = (minDurationSec == null || minDurationSec < 0) ? 2 : minDurationSec;
        int maxRows = (limit == null || limit <= 0) ? 10 : Math.min(limit, props.getDb().getMaxRows());
        String mode = props.getDb().getMode();
        String dialect = normalizeDialect(props.getDb().getDialect());

        try {
            if ("jdbc".equalsIgnoreCase(mode)) {
                String sql = "postgresql".equals(dialect)
                        ? "SELECT pid, usename, state, EXTRACT(EPOCH FROM (now() - query_start))::int AS duration_sec, left(query, 300) AS query " +
                          "FROM pg_stat_activity WHERE state <> 'idle' AND now() - query_start > interval '" + minSec + " seconds' " +
                          "ORDER BY duration_sec DESC LIMIT " + maxRows
                        : "SELECT id, user, host, db, command, time AS duration_sec, state, left(info, 300) AS query " +
                          "FROM information_schema.processlist WHERE command <> 'Sleep' AND time >= " + minSec +
                          " ORDER BY time DESC LIMIT " + maxRows;
                List<Map<String, Object>> rows = runReadOnlyJdbc(sql, maxRows);
                return toJson(true, "jdbc", Map.of("dialect", dialect, "total", rows.size(), "queries", rows),
                        "查询到 " + rows.size() + " 条慢查询", null);
            }
            List<Map<String, Object>> mockSlow = buildMockSlowQueries(dialect, minSec, maxRows);
            return toJson(true, "mock", Map.of("dialect", dialect, "total", mockSlow.size(), "queries", mockSlow),
                    "查询到 " + mockSlow.size() + " 条慢查询", null);
        } catch (Exception e) {
            logger.error("querySlowQueries failed", e);
            return toJson(false, mode, null, "慢查询检索失败", e.getMessage());
        }
    }

    @Tool(description = "Execute a strictly READ-ONLY diagnostic SQL query (SELECT / SHOW / EXPLAIN / read-only WITH only). All write/DDL/multi-statement queries are blocked.")
    public String executeReadOnlyQuery(
            @ToolParam(description = "Single read-only SQL statement (SELECT / SHOW / EXPLAIN)") String sql) {
        ReadOnlySqlGuard.ValidationResult check = sqlGuard.validate(sql);
        if (!check.valid()) {
            return toJson(false, props.getDb().getMode(), null, "SQL 安全校验拒绝执行", check.reason());
        }

        String mode = props.getDb().getMode();
        String dialect = normalizeDialect(props.getDb().getDialect());
        try {
            if ("jdbc".equalsIgnoreCase(mode)) {
                List<Map<String, Object>> rows = runReadOnlyJdbc(check.normalizedSql(), props.getDb().getMaxRows());
                return toJson(true, "jdbc", Map.of("dialect", dialect, "sql", check.normalizedSql(), "rowCount", rows.size(), "rows", rows),
                        "只读查询执行成功，返回 " + rows.size() + " 行", null);
            }
            List<Map<String, Object>> mockRows = buildMockQueryResult(dialect, check.normalizedSql());
            return toJson(true, "mock", Map.of("dialect", dialect, "sql", check.normalizedSql(), "rowCount", mockRows.size(), "rows", mockRows),
                    "只读诊断查询执行成功（Mock），返回 " + mockRows.size() + " 行", null);
        } catch (Exception e) {
            logger.error("executeReadOnlyQuery failed", e);
            return toJson(false, mode, null, "只读查询执行失败", e.getMessage());
        }
    }

    private String inspectJdbcHealth(String dialect) throws Exception {
        String connSql = "postgresql".equals(dialect)
                ? "SELECT state, count(*) AS cnt FROM pg_stat_activity GROUP BY state"
                : "SHOW STATUS WHERE Variable_name IN ('Threads_connected', 'Threads_running', 'Max_used_connections')";
        String lockSql = "postgresql".equals(dialect)
                ? "SELECT pid, wait_event_type, wait_event, state, left(query, 200) AS query FROM pg_stat_activity WHERE wait_event_type = 'Lock' LIMIT 20"
                : "SELECT trx_id, trx_state, trx_started, trx_mysql_thread_id, left(trx_query, 200) AS query FROM information_schema.innodb_trx LIMIT 20";

        List<Map<String, Object>> connections = runReadOnlyJdbc(connSql, 20);
        List<Map<String, Object>> locks = runReadOnlyJdbc(lockSql, 20);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dialect", dialect);
        data.put("connectionSummary", connections);
        data.put("locksOrTransactions", locks);
        return toJson(true, "jdbc", data, "JDBC 数据库健康检查完成", null);
    }

    private List<Map<String, Object>> runReadOnlyJdbc(String sql, int maxRows) throws Exception {
        if (props.getDb().getUrl() == null || props.getDb().getUrl().isBlank()) {
            throw new IllegalStateException("mcp.db.url 未配置");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(
                props.getDb().getUrl(), props.getDb().getUsername(), props.getDb().getPassword())) {
            conn.setReadOnly(true);
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(props.getDb().getQueryTimeoutSeconds());
                stmt.setMaxRows(maxRows);
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            row.put(meta.getColumnLabel(i), rs.getObject(i));
                        }
                        rows.add(row);
                    }
                }
            }
        }
        return rows;
    }

    private Map<String, Object> buildMockHealth(String dialect) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dialect", dialect);
        if ("mysql".equals(dialect)) {
            data.put("threads_connected", 96);
            data.put("max_connections", 100);
            data.put("connection_usage_pct", 96.0);
            data.put("innodb_trx", List.of(
                    Map.of("trx_id", "88412", "trx_state", "LOCK WAIT", "duration_sec", 42, "query", "UPDATE project_reviews SET status='COMPLETED' WHERE id=842")
            ));
        } else {
            data.put("database", "gov_project_approval");
            data.put("active_connections", 20);
            data.put("max_connections", 20);
            data.put("connection_usage_pct", 100.0);
            data.put("idle_in_transaction_count", 11);
            data.put("blocked_locks", List.of(
                    Map.of("blocked_pid", 4182, "blocking_pid", 4109, "relation", "project_reviews",
                            "blocking_state", "idle in transaction", "blocked_duration_sec", 420,
                            "blocked_query", "UPDATE project_reviews SET status='DEFECTS_FOUND' WHERE project_id='PRJ-2026-0839'")
            ));
            data.put("stuck_approval_tasks", Map.of("table", "project_reviews", "status_analyzing_over_10m", 7));
        }
        return data;
    }

    private List<Map<String, Object>> buildMockSlowQueries(String dialect, int minSec, int maxRows) {
        List<Map<String, Object>> list = List.of(
                Map.of(
                        "pid", 4182,
                        "dialect", dialect,
                        "duration_sec", 14.8,
                        "rows_scanned", 482190,
                        "index_used", "NONE (Seq Scan)",
                        "query", "SELECT * FROM project_reviews WHERE status = 'ANALYZING' AND applicant_org LIKE '%交通%' ORDER BY created_at DESC"
                ),
                Map.of(
                        "pid", 4205,
                        "dialect", dialect,
                        "duration_sec", 6.2,
                        "rows_scanned", 195400,
                        "index_used", "idx_fiscal_year",
                        "query", "SELECT p.*, d.defects_json FROM project_reviews p JOIN review_defects d ON p.id = d.review_id WHERE p.fiscal_year = 2026"
                )
        );
        return list.stream()
                .filter(q -> ((Number) q.get("duration_sec")).doubleValue() >= minSec)
                .limit(maxRows)
                .toList();
    }

    private List<Map<String, Object>> buildMockQueryResult(String dialect, String sql) {
        String lower = sql.toLowerCase(Locale.ROOT);
        if (lower.contains("project_reviews")) {
            return List.of(
                    Map.of("project_id", "PRJ-2026-0839", "status", "ANALYZING", "elapsed_min", 18, "dialect", dialect),
                    Map.of("project_id", "PRJ-2026-0841", "status", "ANALYZING", "elapsed_min", 14, "dialect", dialect),
                    Map.of("project_id", "PRJ-2026-0842", "status", "PENDING", "elapsed_min", 4, "dialect", dialect)
            );
        }
        return List.of(Map.of("dialect", dialect, "status", "active", "active_connections", 20, "idle_in_transaction", 11));
    }

    private String normalizeDialect(String d) {
        return "mysql".equalsIgnoreCase(d) ? "mysql" : "postgresql";
    }

    private String toJson(boolean success, String mode, Object data, String message, String error) {
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", success);
            out.put("mode", mode);
            out.put("data", data);
            out.put("message", message);
            if (error != null) out.put("error", error);
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out);
        } catch (Exception e) {
            return "{\"success\":false,\"error\":\"json_serialize_failed\"}";
        }
    }
}
