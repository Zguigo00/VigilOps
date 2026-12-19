package org.example.controller;

import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.report.IncidentReportStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.concurrent.Executor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AlertWebhookControllerTest {

    private MockMvc mockMvc;
    private IncidentReportStore reportStore;
    private UnifiedAgentOrchestrator orchestrator;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        reportStore = new IncidentReportStore();
        ReflectionTestUtils.setField(reportStore, "storePath", tempDir.resolve("reports.json").toString());
        reportStore.init();

        orchestrator = mock(UnifiedAgentOrchestrator.class);
        Executor directExecutor = Runnable::run;
        AlertWebhookController controller = new AlertWebhookController(reportStore, orchestrator, directExecutor, 60);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void batchesFiringAlertsDeduplicatesWithinWindowSupportsForceAndHandlesResolved() throws Exception {
        String firingPayload = """
                {
                  "status": "firing",
                  "alerts": [
                    {
                      "status": "firing",
                      "labels": {"alertname": "PGConnectionPoolExhausted", "service": "rust-approval-api", "severity": "critical"},
                      "annotations": {"description": "sqlx PoolTimedOut"}
                    },
                    {
                      "status": "firing",
                      "labels": {"alertname": "AIAnalysisTimeout", "service": "ai-defect-analyzer", "severity": "critical"},
                      "annotations": {"description": "P99 > 30s"}
                    }
                  ]
                }
                """;

        // 1. First firing batch -> 202 Accepted, 1 combined report
        mockMvc.perform(post("/api/alerts/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firingPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.deduplicated").value(false))
                .andExpect(jsonPath("$.data.alertCount").value(2));

        verify(orchestrator, times(1)).dispatchAiOps(any(), eq("webhook"), any());

        // 2. Duplicate within 60s -> 200 OK, deduplicated=true, NO extra orchestrator run
        mockMvc.perform(post("/api/alerts/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firingPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deduplicated").value(true));

        verify(orchestrator, times(1)).dispatchAiOps(any(), eq("webhook"), any());

        // 3. Duplicate with ?force=true -> 202 Accepted, runs orchestrator again
        mockMvc.perform(post("/api/alerts/webhook?force=true")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firingPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.deduplicated").value(false));

        verify(orchestrator, times(2)).dispatchAiOps(any(), eq("webhook"), any());

        // 4. Resolved webhook -> 200 OK, updates report status, does NOT trigger orchestrator
        String resolvedPayload = """
                {
                  "status": "resolved",
                  "alerts": [
                    {"status": "resolved", "labels": {"alertname": "PGConnectionPoolExhausted", "service": "rust-approval-api"}},
                    {"status": "resolved", "labels": {"alertname": "AIAnalysisTimeout", "service": "ai-defect-analyzer"}}
                  ]
                }
                """;

        mockMvc.perform(post("/api/alerts/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resolvedPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolvedUpdated").value(2));

        verify(orchestrator, times(2)).dispatchAiOps(any(), eq("webhook"), any());
    }
}
