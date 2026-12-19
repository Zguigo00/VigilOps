package org.example.mcp.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.mcp.config.McpServerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * MCP 外部工具 1：日志查询工具（支持本地真实日志文件读取 + Rust 政府审批场景 Mock）
 */
@Component
public class LogQueryMcpTool {

    private static final Logger logger = LoggerFactory.getLogger(LogQueryMcpTool.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final McpServerProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public LogQueryMcpTool(McpServerProperties props) {
        this.props = props;
    }

    @Tool(description = "List all available log topics for the monitored system (Rust government project approval system: rust-approval-api, ai-defect-analyzer, rag-knowledge-pipeline, postgresql-slow-log). Call this before queryLogs.")
    public String getAvailableLogTopics() {
        List<Map<String, Object>> topics = List.of(
                Map.of(
                        "topic", "rust-approval-api",
                        "description", "Rust 政府项目审批主服务（Axum/sqlx）HTTP 与数据库连接池日志",
                        "relatedAlerts", List.of("PGConnectionPoolExhausted", "RustServiceUnavailable", "StuckApprovalTask"),
                        "exampleKeywords", List.of("PoolTimedOut", "500", "ANALYZING", "deadlock")
                ),
                Map.of(
                        "topic", "ai-defect-analyzer",
                        "description", "AI 项目缺陷分析工作流日志（大模型调用、超时、限流、审单状态流转）",
                        "relatedAlerts", List.of("AIAnalysisTimeout", "StuckApprovalTask"),
                        "exampleKeywords", List.of("timeout", "429", "Throttling", "defect_report")
                ),
                Map.of(
                        "topic", "rag-knowledge-pipeline",
                        "description", "审批知识库文档解析（大 PDF/DOCX）、分片与向量检索日志",
                        "relatedAlerts", List.of("DocParseHighMemory", "RagRetrievalSlow"),
                        "exampleKeywords", List.of("OOM", "memory", "embedding", "pdf_extract", "slow")
                ),
                Map.of(
                        "topic", "postgresql-slow-log",
                        "description", "PostgreSQL 慢查询、长事务与锁等待日志",
                        "relatedAlerts", List.of("PGConnectionPoolExhausted", "StuckApprovalTask"),
                        "exampleKeywords", List.of("duration", "project_reviews", "lock", "idle in transaction")
                )
        );
        return toJson(true, props.getLogs().getMode(), Map.of("topics", topics), "共发现 " + topics.size() + " 个可用日志主题", null);
    }

    @Tool(description = "Query application, AI analyzer, RAG pipeline, or database logs by topic, keyword, level (ERROR/WARN/INFO), and limit (default 20, max 100).")
    public String queryLogs(
            @ToolParam(description = "Log topic name, e.g. rust-approval-api, ai-defect-analyzer, rag-knowledge-pipeline, postgresql-slow-log") String topic,
            @ToolParam(description = "Optional keyword filter, e.g. PoolTimedOut, timeout, 429, OOM, ANALYZING") String keyword,
            @ToolParam(description = "Optional log level filter: ERROR, WARN, INFO") String level,
            @ToolParam(description = "Max log entries to return, default 20, max 100") Integer limit) {
        int max = (limit == null || limit <= 0) ? 20 : Math.min(limit, 100);
        String safeTopic = (topic == null || topic.isBlank()) ? "rust-approval-api" : topic.trim().toLowerCase(Locale.ROOT);
        String safeKeyword = keyword == null ? "" : keyword.trim();
        String safeLevel = level == null ? "" : level.trim().toUpperCase(Locale.ROOT);
        String mode = props.getLogs().getMode();

        try {
            if ("file".equalsIgnoreCase(mode)) {
                return queryFromFile(safeTopic, safeKeyword, safeLevel, max);
            }
            List<Map<String, Object>> logs = buildRustApprovalMockLogs(safeTopic, safeKeyword, safeLevel, max);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("topic", safeTopic);
            data.put("keyword", safeKeyword);
            data.put("level", safeLevel);
            data.put("total", logs.size());
            data.put("logs", logs);
            return toJson(true, "mock", data, "成功检索到 " + logs.size() + " 条日志", null);
        } catch (Exception e) {
            logger.error("queryLogs failed", e);
            return toJson(false, mode, null, "日志查询失败", e.getMessage());
        }
    }

    private String queryFromFile(String topic, String keyword, String level, int limit) throws Exception {
        String configuredPath = props.getLogs().getFiles().get(topic);
        if (configuredPath == null || configuredPath.isBlank()) {
            return toJson(false, "file", null, "未配置主题对应的日志文件路径: " + topic, "Missing mcp.logs.files." + topic);
        }
        Path path = Paths.get(configuredPath).normalize();
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            return toJson(false, "file", null, "日志文件不存在: " + path, "File not found");
        }

        String tailText = readTail(path, props.getLogs().getMaxFileBytes());
        String[] lines = tailText.split("\\R");
        List<Map<String, Object>> matched = new ArrayList<>();
        String kwLower = keyword.toLowerCase(Locale.ROOT);

        for (int i = lines.length - 1; i >= 0 && matched.size() < limit; i--) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (!level.isEmpty() && !line.toUpperCase(Locale.ROOT).contains(level)) continue;
            if (!kwLower.isEmpty() && !line.toLowerCase(Locale.ROOT).contains(kwLower)) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("lineNumber", i + 1);
            entry.put("topic", topic);
            entry.put("raw", line);
            matched.add(entry);
        }
        Collections.reverse(matched);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("topic", topic);
        data.put("file", path.toString());
        data.put("total", matched.size());
        data.put("logs", matched);
        return toJson(true, "file", data, "从本地日志文件检索到 " + matched.size() + " 条匹配记录", null);
    }

    private String readTail(Path path, int maxBytes) throws Exception {
        long fileLen = Files.size(path);
        long start = Math.max(0, fileLen - maxBytes);
        int toRead = (int) (fileLen - start);
        byte[] buf = new byte[toRead];
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r")) {
            raf.seek(start);
            raf.readFully(buf);
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    private List<Map<String, Object>> buildRustApprovalMockLogs(String topic, String keyword, String level, int limit) {
        Instant now = Instant.now();
        List<Map<String, Object>> all = new ArrayList<>();

        switch (topic) {
            case "rust-approval-api" -> {
                all.add(entry(now, 2, "ERROR", "rust-approval-api", "sqlx::Error::PoolTimedOut: timed out while waiting for an open connection (max_connections=20, active=20, idle=0) on POST /api/v1/projects/review"));
                all.add(entry(now, 4, "ERROR", "rust-approval-api", "HTTP 500 on POST /api/v1/projects/review project_id=PRJ-2026-0842 cause=sqlx::Error::PoolTimedOut"));
                all.add(entry(now, 7, "WARN", "rust-approval-api", "Approval task PRJ-2026-0839 stuck in status=ANALYZING for 18m32s without defect_report update"));
                all.add(entry(now, 11, "INFO", "rust-approval-api", "Received new government project proposal PRJ-2026-0842 size=42.6MB"));
            }
            case "ai-defect-analyzer" -> {
                all.add(entry(now, 3, "ERROR", "ai-defect-analyzer", "LLM defect analysis timed out after 60000ms for project_id=PRJ-2026-0841 (upstream HTTP 429 Throttling.RateQuota, retries=3)"));
                all.add(entry(now, 6, "WARN", "ai-defect-analyzer", "Prompt context exceeded 18500 tokens due to unchunked attachment table; latency=54200ms"));
                all.add(entry(now, 9, "ERROR", "ai-defect-analyzer", "tokio::time::error::Elapsed during AI defect comparison against policy KB for PRJ-2026-0839"));
            }
            case "rag-knowledge-pipeline" -> {
                all.add(entry(now, 5, "WARN", "rag-knowledge-pipeline", "High RSS memory 3.68GB/4.00GB while extracting 180-page scanned PDF proposal_2026_infra.pdf (pdf_extract buffer spike)"));
                all.add(entry(now, 8, "ERROR", "rag-knowledge-pipeline", "Knowledge base vector search latency=4380ms (threshold=1500ms) during defect rule lookup, topK=12"));
                all.add(entry(now, 12, "WARN", "rag-knowledge-pipeline", "Concurrent document uploads (6 files) queued on blocking tokio spawn_blocking pool"));
            }
            case "postgresql-slow-log" -> {
                all.add(entry(now, 2, "WARN", "postgresql", "duration: 14820.4 ms  statement: SELECT * FROM project_reviews WHERE status = 'ANALYZING' AND applicant_org LIKE '%交通%' ORDER BY created_at DESC (Seq Scan rows=482190)"));
                all.add(entry(now, 5, "ERROR", "postgresql", "pid=4182 waiting for ShareLock on transaction 984122 (table=project_reviews); blocked by pid=4109 state='idle in transaction' for 420s"));
                all.add(entry(now, 9, "WARN", "postgresql", "duration: 6150.2 ms  statement: SELECT p.*, d.defects_json FROM project_reviews p JOIN review_defects d ON p.id = d.review_id WHERE p.fiscal_year = 2026"));
            }
            default -> {
                all.add(entry(now, 3, "ERROR", topic, "Unrecognized topic fallback: rust-approval-api detected PoolTimedOut and AI analysis timeout"));
            }
        }

        String kwLower = keyword.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> filtered = all.stream()
                .filter(e -> level.isEmpty() || level.equalsIgnoreCase(String.valueOf(e.get("level"))))
                .filter(e -> kwLower.isEmpty() || e.toString().toLowerCase(Locale.ROOT).contains(kwLower))
                .limit(limit)
                .toList();
        return filtered.isEmpty() ? all.stream().limit(limit).toList() : filtered;
    }

    private Map<String, Object> entry(Instant now, int minsAgo, String level, String service, String msg) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("timestamp", FMT.format(now.minus(minsAgo, ChronoUnit.MINUTES)));
        map.put("level", level);
        map.put("service", service);
        map.put("message", msg);
        return map;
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
