package org.example.mcp.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.example.mcp.config.McpServerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

/**
 * MCP 外部工具 4：联网技术资料查询工具（支持实时 HTTP 搜索 + 断网/超时内置技术知识降级）
 */
@Component
public class WebSearchMcpTool {

    private static final Logger logger = LoggerFactory.getLogger(WebSearchMcpTool.class);

    private final McpServerProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final OkHttpClient httpClient;

    public WebSearchMcpTool(McpServerProperties props) {
        this.props = props;
        int ms = Math.max(1000, props.getWebsearch().getTimeoutMs());
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofMillis(ms))
                .readTimeout(Duration.ofMillis(ms))
                .callTimeout(Duration.ofMillis(ms))
                .build();
    }

    @Tool(description = "Search public web technical documentation and error troubleshooting guides (e.g. sqlx::Error::PoolTimedOut, PostgreSQL lock wait, DashScope 429 Throttling, Milvus errors).")
    public String searchTechDocs(
            @ToolParam(description = "Search query or error message") String query,
            @ToolParam(description = "Max results, default 3, max 5") Integer maxResults) {
        if (query == null || query.isBlank()) {
            return toJson(false, props.getWebsearch().getMode(), null, "搜索关键词不能为空", "empty query");
        }
        int limit = (maxResults == null || maxResults <= 0) ? 3 : Math.min(maxResults, 5);
        String mode = props.getWebsearch().getMode();

        if (!"mock".equalsIgnoreCase(mode)) {
            List<Map<String, String>> live = tryLiveSearch(query.trim(), limit);
            if (!live.isEmpty()) {
                return toJson(true, mode, Map.of("query", query, "source", "live", "results", live),
                        "联网检索到 " + live.size() + " 条参考资料", null);
            }
            if ("live".equalsIgnoreCase(mode)) {
                return toJson(false, "live", Map.of("query", query, "source", "live", "results", List.of()),
                        "联网搜索无结果或网络不可达", "no live search results");
            }
        }

        List<Map<String, String>> fallback = searchBuiltInFallback(query.trim(), limit);
        return toJson(true, mode, Map.of("query", query, "source", "fallback", "results", fallback),
                "已返回 " + fallback.size() + " 条技术排障参考（离线降级库）", null);
    }

    private List<Map<String, String>> tryLiveSearch(String query, int limit) {
        try {
            HttpUrl url = HttpUrl.parse("https://api.duckduckgo.com/")
                    .newBuilder()
                    .addQueryParameter("q", query)
                    .addQueryParameter("format", "json")
                    .addQueryParameter("no_html", "1")
                    .addQueryParameter("skip_disambig", "1")
                    .build();
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "OnCallAgent-MCP/2.0")
                    .get()
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return List.of();
                JsonNode root = mapper.readTree(resp.body().string());
                List<Map<String, String>> results = new ArrayList<>();
                String abs = root.path("AbstractText").asText("");
                if (!abs.isBlank()) {
                    results.add(Map.of(
                            "title", root.path("Heading").asText(query),
                            "snippet", abs,
                            "url", root.path("AbstractURL").asText("https://duckduckgo.com")
                    ));
                }
                for (JsonNode topic : root.path("RelatedTopics")) {
                    if (results.size() >= limit) break;
                    String text = topic.path("Text").asText("");
                    if (!text.isBlank()) {
                        results.add(Map.of(
                                "title", text.length() > 60 ? text.substring(0, 60) + "..." : text,
                                "snippet", text,
                                "url", topic.path("FirstURL").asText("https://duckduckgo.com")
                        ));
                    }
                }
                return results;
            }
        } catch (Exception e) {
            logger.debug("Live web search unavailable, falling back: {}", e.getMessage());
            return List.of();
        }
    }

    private List<Map<String, String>> searchBuiltInFallback(String query, int limit) {
        String q = query.toLowerCase(Locale.ROOT);
        List<Map<String, String>> kb = List.of(
                Map.of("keys", "pooltimedout sqlx connection pool postgres pg",
                        "title", "Rust sqlx::Error::PoolTimedOut 排查与调优指南",
                        "snippet", "当 sqlx PgPool 所有连接被长时间占用（常见于事务内执行外部 HTTP/LLM 调用导致 idle in transaction 堆积）时触发 PoolTimedOut。建议：1) 将 AI 调用移出数据库事务；2) 设置 PostgreSQL idle_in_transaction_session_timeout；3) 合理调整 max_connections 与 acquire_timeout。",
                        "url", "https://docs.rs/sqlx/latest/sqlx/pool/struct.PoolOptions.html"),
                Map.of("keys", "deadlock lock sharelock pg_locks postgres",
                        "title", "PostgreSQL 锁等待与死锁定位手册",
                        "snippet", "通过 pg_stat_activity 关联 pg_blocking_pids(pid) 找出阻塞源进程；对长时间 idle in transaction 的会话使用 pg_terminate_backend(pid) 止血，并为 WHERE 高频过滤列补建复合索引减少表扫锁冲突。",
                        "url", "https://www.postgresql.org/docs/current/explicit-locking.html"),
                Map.of("keys", "429 throttling ratequota dashscope timeout llm",
                        "title", "大模型 API 429 限流与超时治理最佳实践",
                        "snippet", "429 Throttling.RateQuota 表示触发 RPM/TPM 限流。建议：1) 引入令牌桶限流与指数退避重试；2) 控制单次 Prompt 上下文长度，先分片筛选再送大模型；3) 长任务改异步状态机队列并配置分段超时。",
                        "url", "https://help.aliyun.com/zh/model-studio/error-code"),
                Map.of("keys", "oom memory pdf pdf_extract rust rss",
                        "title", "Rust 大 PDF 解析内存暴涨（RSS 飙升）优化",
                        "snippet", "大体积扫描 PDF 一次性加载并并发解析会造成内存尖峰。建议限制单文件大小、使用流式分页提取、用 Semaphore 限制并发解析任务数（如 ≤ 2），并及时 drop 中间字节缓冲。",
                        "url", "https://docs.rs/tokio/latest/tokio/sync/struct.Semaphore.html"),
                Map.of("keys", "milvus collection not loaded ivf_flat",
                        "title", "Milvus Collection Not Loaded 与检索性能优化",
                        "snippet", "Milvus 执行检索或删除前必须先调用 loadCollection。小规模数据推荐 IVF_FLAT + nprobe=10；百万级以上建议切换 HNSW 索引并配合标量元数据过滤。",
                        "url", "https://milvus.io/docs/load_collection.md")
        );

        List<Map<String, String>> matched = new ArrayList<>();
        for (Map<String, String> item : kb) {
            String[] keys = item.get("keys").split("\\s+");
            for (String k : keys) {
                if (q.contains(k)) {
                    matched.add(Map.of("title", item.get("title"), "snippet", item.get("snippet"), "url", item.get("url")));
                    break;
                }
            }
            if (matched.size() >= limit) break;
        }
        if (matched.isEmpty()) {
            matched.add(Map.of(
                    "title", "通用排障参考: " + query,
                    "snippet", "未命中本地离线错误词条，建议结合日志堆栈、数据库活跃连接及内部 Runbook 文档进一步交叉验证。",
                    "url", "local://fallback"
            ));
        }
        return matched;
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
