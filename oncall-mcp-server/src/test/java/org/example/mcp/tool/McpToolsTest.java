package org.example.mcp.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.mcp.config.McpServerProperties;
import org.example.mcp.security.ReadOnlySqlGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class McpToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void logToolReturnsRustApprovalMockLogsAndReadsRealFileMode(@TempDir Path tempDir) throws Exception {
        McpServerProperties props = new McpServerProperties();
        LogQueryMcpTool mockTool = new LogQueryMcpTool(props);

        JsonNode topics = mapper.readTree(mockTool.getAvailableLogTopics());
        assertTrue(topics.get("success").asBoolean());
        assertTrue(topics.toString().contains("rust-approval-api"));
        assertTrue(topics.toString().contains("ai-defect-analyzer"));

        JsonNode mockLogs = mapper.readTree(mockTool.queryLogs("rust-approval-api", "PoolTimedOut", "ERROR", 10));
        assertTrue(mockLogs.get("success").asBoolean());
        assertTrue(mockLogs.get("data").get("total").asInt() >= 1);
        assertTrue(mockLogs.toString().contains("PoolTimedOut"));

        // File mode test
        Path logFile = tempDir.resolve("rust-approval.log");
        Files.writeString(logFile,
                "2026-12-12T10:00:01Z INFO rust_approval_api::handler started review\n" +
                "2026-12-12T10:00:05Z ERROR rust_approval_api::db sqlx::Error::PoolTimedOut waiting for connection\n" +
                "2026-12-12T10:00:06Z WARN rust_approval_api::ai upstream timeout\n");

        McpServerProperties fileProps = new McpServerProperties();
        fileProps.getLogs().setMode("file");
        fileProps.getLogs().setFiles(Map.of("rust-approval-api", logFile.toString()));
        LogQueryMcpTool fileTool = new LogQueryMcpTool(fileProps);

        JsonNode fileRes = mapper.readTree(fileTool.queryLogs("rust-approval-api", "PoolTimedOut", "ERROR", 10));
        assertTrue(fileRes.get("success").asBoolean());
        assertEquals("file", fileRes.get("mode").asText());
        assertEquals(1, fileRes.get("data").get("total").asInt());
    }

    @Test
    void alertMetricsToolReturnsRustApprovalMockAlertsAndGuardsProbeHost() throws Exception {
        McpServerProperties props = new McpServerProperties();
        AlertMetricsMcpTool tool = new AlertMetricsMcpTool(props);

        JsonNode alerts = mapper.readTree(tool.queryPrometheusAlerts());
        assertTrue(alerts.get("success").asBoolean());
        assertTrue(alerts.toString().contains("AIAnalysisTimeout"));
        assertTrue(alerts.toString().contains("PGConnectionPoolExhausted"));
        assertTrue(alerts.toString().contains("DocParseHighMemory"));

        JsonNode blocked = mapper.readTree(tool.probeTargetService("http://169.254.169.254/latest/meta-data"));
        assertFalse(blocked.get("success").asBoolean());
        assertTrue(blocked.get("error").asText().contains("白名单"));
        assertFalse(tool.isFollowRedirectsEnabled(), "HTTP redirects must be disabled to prevent SSRF bypass");
    }

    @Test
    void databaseToolSupportsPostgresAndMysqlMockAndBlocksWrites() throws Exception {
        ReadOnlySqlGuard guard = new ReadOnlySqlGuard();

        McpServerProperties pgProps = new McpServerProperties();
        pgProps.getDb().setMode("mock");
        pgProps.getDb().setDialect("postgresql");
        DatabaseMcpTool pgTool = new DatabaseMcpTool(pgProps, guard);

        JsonNode pgHealth = mapper.readTree(pgTool.inspectDatabaseHealth());
        assertTrue(pgHealth.get("success").asBoolean());
        assertTrue(pgHealth.toString().contains("postgresql"));
        assertTrue(pgHealth.toString().contains("project_reviews"));

        JsonNode pgSlow = mapper.readTree(pgTool.querySlowQueries(2, 5));
        assertTrue(pgSlow.get("success").asBoolean());
        assertTrue(pgSlow.toString().contains("project_reviews"));

        JsonNode rejected = mapper.readTree(pgTool.executeReadOnlyQuery("DROP TABLE project_reviews"));
        assertFalse(rejected.get("success").asBoolean());

        McpServerProperties mysqlProps = new McpServerProperties();
        mysqlProps.getDb().setMode("mock");
        mysqlProps.getDb().setDialect("mysql");
        DatabaseMcpTool mysqlTool = new DatabaseMcpTool(mysqlProps, guard);

        JsonNode mysqlHealth = mapper.readTree(mysqlTool.inspectDatabaseHealth());
        assertTrue(mysqlHealth.get("success").asBoolean());
        assertTrue(mysqlHealth.toString().contains("mysql"));
        assertTrue(mysqlHealth.toString().contains("innodb_trx"));
    }

    @Test
    void webSearchToolHybridModeReturnsStructuredTechGuidance() throws Exception {
        McpServerProperties props = new McpServerProperties();
        props.getWebsearch().setMode("hybrid");
        props.getWebsearch().setTimeoutMs(1500);
        WebSearchMcpTool tool = new WebSearchMcpTool(props);

        JsonNode res = mapper.readTree(tool.searchTechDocs("sqlx::Error::PoolTimedOut", 3));
        assertTrue(res.get("success").asBoolean());
        assertTrue(res.get("data").get("results").size() >= 1);
        assertNotNull(res.get("data").get("source").asText());
    }
}
