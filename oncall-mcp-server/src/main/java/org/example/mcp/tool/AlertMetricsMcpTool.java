package org.example.mcp.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.example.mcp.config.McpServerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * MCP 外部工具 2：Prometheus 告警查询 + Rust 目标服务主动健康/延迟探针
 */
@Component
public class AlertMetricsMcpTool {

    private static final Logger logger = LoggerFactory.getLogger(AlertMetricsMcpTool.class);

    private final McpServerProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final OkHttpClient httpClient;

    public AlertMetricsMcpTool(McpServerProperties props) {
        this.props = props;
        int sec = Math.max(2, props.getPrometheus().getTimeoutSeconds());
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(sec))
                .readTimeout(Duration.ofSeconds(sec))
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public boolean isFollowRedirectsEnabled() {
        return httpClient.followRedirects() || httpClient.followSslRedirects();
    }

    @Tool(description = "Query currently active/firing alerts from Prometheus (or live target health probe / Rust approval scenario mock). Returns deduplicated alert names, severity, service, description, active time, and duration.")
    public String queryPrometheusAlerts() {
        String mode = props.getPrometheus().getMode();
        try {
            if ("prometheus".equalsIgnoreCase(mode)) {
                List<Map<String, Object>> alerts = fetchPrometheusAlerts();
                return toJson(true, "prometheus", Map.of("alerts", alerts, "total", alerts.size()),
                        "从 Prometheus 获取到 " + alerts.size() + " 条活动告警", null);
            }
            if ("probe".equalsIgnoreCase(mode)) {
                return probeAndSynthesizeAlerts(props.getProbe().getDefaultTargetUrl());
            }
            List<Map<String, Object>> alerts = buildRustApprovalMockAlerts();
            return toJson(true, "mock", Map.of("alerts", alerts, "total", alerts.size()),
                    "检索到 " + alerts.size() + " 条活动告警（Rust 政府审批系统场景）", null);
        } catch (Exception e) {
            logger.error("queryPrometheusAlerts failed", e);
            return toJson(false, mode, null, "查询告警失败", e.getMessage());
        }
    }

    @Tool(description = "Actively probe a target HTTP health or metrics endpoint (restricted to whitelisted hosts like localhost/127.0.0.1) to check reachability, HTTP status code, and latency in milliseconds.")
    public String probeTargetService(
            @ToolParam(description = "Target health/metrics URL, e.g. http://localhost:8080/health") String targetUrl) {
        String url = (targetUrl == null || targetUrl.isBlank())
                ? props.getProbe().getDefaultTargetUrl()
                : targetUrl.trim();
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) || host == null) {
                return toJson(false, "probe", null, "非法目标 URL", "仅支持 http/https 协议");
            }
            boolean allowed = props.getProbe().getAllowedHosts().stream()
                    .anyMatch(h -> h.equalsIgnoreCase(host));
            if (!allowed) {
                return toJson(false, "probe", null, "目标主机不在白名单中", "主机 " + host + " 未在 mcp.probe.allowed-hosts 白名单内，已拦截防 SSRF");
            }

            Request.Builder rb = new Request.Builder().url(url).get();
            if (props.getProbe().getHeaders() != null) {
                props.getProbe().getHeaders().forEach(rb::addHeader);
            }
            long start = System.currentTimeMillis();
            try (Response resp = httpClient.newCall(rb.build()).execute()) {
                long latencyMs = System.currentTimeMillis() - start;
                String snippet = resp.body() != null ? resp.body().string() : "";
                if (snippet.length() > 500) snippet = snippet.substring(0, 500) + "...";
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("url", url);
                data.put("reachable", true);
                data.put("statusCode", resp.code());
                data.put("healthy", resp.isSuccessful() && latencyMs < props.getProbe().getLatencyThresholdMs());
                data.put("latencyMs", latencyMs);
                data.put("bodyPreview", snippet);
                return toJson(true, "probe", data, "探测完成: HTTP " + resp.code() + " (" + latencyMs + "ms)", null);
            }
        } catch (Exception e) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("url", url);
            data.put("reachable", false);
            data.put("healthy", false);
            return toJson(true, "probe", data, "目标服务不可达: " + e.getMessage(), e.getMessage());
        }
    }

    private String probeAndSynthesizeAlerts(String url) throws Exception {
        JsonNode probeNode = mapper.readTree(probeTargetService(url));
        List<Map<String, Object>> alerts = new ArrayList<>();
        JsonNode data = probeNode.get("data");
        if (data != null && (!data.path("reachable").asBoolean(false) || !data.path("healthy").asBoolean(false))) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("alert_name", data.path("reachable").asBoolean(false) ? "SlowResponse" : "RustServiceUnavailable");
            a.put("severity", "critical");
            a.put("service", "rust-approval-api");
            a.put("state", "firing");
            a.put("description", "主动探针检测到 " + url + " 异常: " + probeNode.path("message").asText());
            a.put("active_at", Instant.now().toString());
            a.put("duration", "1m0s");
            alerts.add(a);
        }
        return toJson(true, "probe", Map.of("alerts", alerts, "total", alerts.size()),
                "探针检测生成 " + alerts.size() + " 条告警", null);
    }

    private List<Map<String, Object>> fetchPrometheusAlerts() throws Exception {
        String apiUrl = props.getPrometheus().getBaseUrl() + "/api/v1/alerts";
        Request req = new Request.Builder().url(apiUrl).get().build();
        try (Response resp = httpClient.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new RuntimeException("Prometheus HTTP " + resp.code());
            }
            JsonNode root = mapper.readTree(resp.body().string());
            if (!"success".equals(root.path("status").asText())) {
                throw new RuntimeException("Prometheus status: " + root.path("status").asText());
            }
            Set<String> seen = new HashSet<>();
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode alert : root.path("data").path("alerts")) {
                String name = alert.path("labels").path("alertname").asText("UnknownAlert");
                if (!seen.add(name)) continue;
                String activeAt = alert.path("activeAt").asText("");
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("alert_name", name);
                item.put("severity", alert.path("labels").path("severity").asText("warning"));
                item.put("service", alert.path("labels").path("service").asText(alert.path("labels").path("job").asText("unknown")));
                item.put("state", alert.path("state").asText("firing"));
                item.put("description", alert.path("annotations").path("description").asText(""));
                item.put("active_at", activeAt);
                item.put("duration", calcDuration(activeAt));
                out.add(item);
            }
            return out;
        }
    }

    private List<Map<String, Object>> buildRustApprovalMockAlerts() {
        Instant now = Instant.now();
        return List.of(
                mockAlert("PGConnectionPoolExhausted", "critical", "rust-approval-api",
                        "Rust 政府项目审批服务 sqlx PostgreSQL 连接池活跃数 20/20（100%），/api/v1/projects/review 持续报 PoolTimedOut",
                        now.minus(18, ChronoUnit.MINUTES)),
                mockAlert("AIAnalysisTimeout", "critical", "ai-defect-analyzer",
                        "项目缺陷 AI 分析任务 P99 耗时达 58.4s（阈值 30s），部分新增审批项目卡在 ANALYZING 状态",
                        now.minus(14, ChronoUnit.MINUTES)),
                mockAlert("DocParseHighMemory", "warning", "rag-knowledge-pipeline",
                        "知识库与申报书 PDF 解析进程 RSS 内存升至 3.68GB/4.00GB（92%），存在 OOM 风险",
                        now.minus(9, ChronoUnit.MINUTES))
        );
    }

    private Map<String, Object> mockAlert(String name, String severity, String service, String desc, Instant activeAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("alert_name", name);
        m.put("severity", severity);
        m.put("service", service);
        m.put("state", "firing");
        m.put("description", desc);
        m.put("active_at", activeAt.toString());
        m.put("duration", calcDuration(activeAt.toString()));
        return m;
    }

    private String calcDuration(String activeAtStr) {
        try {
            Duration d = Duration.between(Instant.parse(activeAtStr), Instant.now());
            long h = d.toHours(), m = d.toMinutes() % 60, s = d.getSeconds() % 60;
            return h > 0 ? String.format("%dh%dm%ds", h, m, s) : String.format("%dm%ds", m, s);
        } catch (Exception e) {
            return "unknown";
        }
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
