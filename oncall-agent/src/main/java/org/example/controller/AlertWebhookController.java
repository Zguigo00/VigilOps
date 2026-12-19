package org.example.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.report.IncidentReport;
import org.example.report.IncidentReportStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 端到端告警 Webhook 接收与历史报告查询控制器
 * 兼容 Prometheus Alertmanager v4 Webhook 与 Rust 服务简化告警 JSON。
 */
@RestController
@RequestMapping("/api")
public class AlertWebhookController {

    private static final Logger logger = LoggerFactory.getLogger(AlertWebhookController.class);

    private final IncidentReportStore reportStore;
    private final UnifiedAgentOrchestrator orchestrator;
    private final Executor asyncExecutor;
    private final int dedupWindowSeconds;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public AlertWebhookController(
            IncidentReportStore reportStore,
            UnifiedAgentOrchestrator orchestrator,
            @Value("${aiops.webhook.dedup-window-seconds:60}") int dedupWindowSeconds) {
        this(reportStore, orchestrator, Executors.newCachedThreadPool(), dedupWindowSeconds);
    }

    AlertWebhookController(
            IncidentReportStore reportStore,
            UnifiedAgentOrchestrator orchestrator,
            Executor asyncExecutor,
            int dedupWindowSeconds) {
        this.reportStore = reportStore;
        this.orchestrator = orchestrator;
        this.asyncExecutor = asyncExecutor;
        this.dedupWindowSeconds = dedupWindowSeconds;
    }

    @PostMapping("/alerts/webhook")
    public ResponseEntity<Map<String, Object>> receiveWebhook(
            @RequestBody String rawPayload,
            @RequestParam(name = "force", defaultValue = "false") boolean force) {
        try {
            JsonNode root = mapper.readTree(rawPayload);
            ParsedWebhook parsed = parsePayload(root);

            if (parsed.firingAlerts.isEmpty() && !parsed.resolvedFingerprints.isEmpty()) {
                int updated = 0;
                for (String fp : parsed.resolvedFingerprints) {
                    updated += reportStore.markResolvedByFingerprint(fp);
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("status", "resolved");
                data.put("resolvedUpdated", updated);
                return ResponseEntity.ok(Map.of("code", 200, "message", "告警恢复状态已更新", "data", data));
            }

            if (parsed.firingAlerts.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("code", 400, "message", "未检测到有效 firing 告警"));
            }

            String fingerprint = parsed.firingFingerprint;
            IncidentReportStore.CreateOrDedupResult atomicRes = reportStore.createIfNotDuplicate(
                    fingerprint, "webhook", parsed.firingAlertNames, dedupWindowSeconds, force);
            IncidentReport report = atomicRes.report();

            if (atomicRes.deduplicated()) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("incidentId", report.getId());
                data.put("status", report.getStatus());
                data.put("deduplicated", true);
                data.put("alertCount", parsed.firingAlertNames.size());
                return ResponseEntity.ok(Map.of("code", 200, "message", "冷却窗口内重复告警已合并去重", "data", data));
            }
            String normalizedAlertJson = mapper.writeValueAsString(parsed.firingAlerts);
            asyncExecutor.execute(() -> {
                try {
                    orchestrator.dispatchAiOps(normalizedAlertJson, "webhook", report.getId());
                } catch (Exception e) {
                    logger.error("Webhook 异步排障失败: incidentId={}", report.getId(), e);
                    reportStore.fail(report.getId(), e.getMessage(), System.currentTimeMillis() - report.getCreatedAtEpochMs());
                }
            });

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("incidentId", report.getId());
            data.put("status", "RUNNING");
            data.put("deduplicated", false);
            data.put("alertCount", parsed.firingAlertNames.size());
            data.put("alerts", parsed.firingAlertNames);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(Map.of("code", 202, "message", "已接收告警并启动自动化排障", "data", data));

        } catch (Exception e) {
            logger.error("解析告警 Webhook 失败", e);
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", "Webhook 报文解析失败: " + e.getMessage()));
        }
    }

    @GetMapping("/ai_ops/reports")
    public ResponseEntity<Map<String, Object>> listReports() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("stats", reportStore.getLatencyStats());
        data.put("reports", reportStore.listAll());
        return ResponseEntity.ok(Map.of("code", 200, "message", "success", "data", data));
    }

    @GetMapping("/ai_ops/reports/{id}")
    public ResponseEntity<Map<String, Object>> getReport(@PathVariable String id) {
        return reportStore.findById(id)
                .map(r -> ResponseEntity.ok(Map.<String, Object>of("code", 200, "message", "success", "data", r)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("code", 404, "message", "未找到告警报告: " + id)));
    }

    private ParsedWebhook parsePayload(JsonNode root) {
        List<JsonNode> firingAlerts = new ArrayList<>();
        List<String> firingNames = new ArrayList<>();
        List<String> firingKeys = new ArrayList<>();
        List<String> resolvedKeys = new ArrayList<>();

        if (root.has("alerts") && root.get("alerts").isArray()) {
            String topStatus = root.path("status").asText("firing");
            for (JsonNode a : root.get("alerts")) {
                String st = a.path("status").asText(topStatus);
                String name = a.path("labels").path("alertname").asText("UnknownAlert");
                String svc = a.path("labels").path("service").asText(a.path("labels").path("instance").asText("default"));
                if ("resolved".equalsIgnoreCase(st)) {
                    resolvedKeys.add(name + "@" + svc);
                } else {
                    firingAlerts.add(a);
                    firingNames.add(name);
                    firingKeys.add(name + "@" + svc);
                }
            }
        } else if (root.has("alertname") || root.has("alert_name")) {
            String st = root.path("status").asText("firing");
            String name = root.has("alertname") ? root.path("alertname").asText() : root.path("alert_name").asText();
            String svc = root.path("service").asText("rust-approval-api");
            if ("resolved".equalsIgnoreCase(st)) {
                resolvedKeys.add(name + "@" + svc);
            } else {
                firingAlerts.add(root);
                firingNames.add(name);
                firingKeys.add(name + "@" + svc);
            }
        }

        Collections.sort(firingKeys);
        Collections.sort(resolvedKeys);
        String firingFp = String.join("|", firingKeys);
        List<String> resolvedFps = resolvedKeys.isEmpty() ? List.of() : List.of(String.join("|", resolvedKeys));
        return new ParsedWebhook(firingAlerts, firingNames, firingFp, resolvedFps);
    }

    private record ParsedWebhook(
            List<JsonNode> firingAlerts,
            List<String> firingAlertNames,
            String firingFingerprint,
            List<String> resolvedFingerprints) {}
}
