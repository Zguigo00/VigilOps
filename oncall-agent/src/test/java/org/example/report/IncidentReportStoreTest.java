package org.example.report;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class IncidentReportStoreTest {

    @Test
    void persistsReloadsDeduplicatesResolvesAndComputesLatencyStats(@TempDir Path tempDir) {
        String path = tempDir.resolve("incident-reports.json").toString();
        IncidentReportStore store = new IncidentReportStore();
        ReflectionTestUtils.setField(store, "storePath", path);
        store.init();

        IncidentReport r1 = store.createRunning("fp-pg-pool", "webhook", List.of("PGConnectionPoolExhausted"));
        assertTrue(store.findActiveOrRecentByFingerprint("fp-pg-pool", 60).isPresent());
        assertEquals(r1.getId(), store.findActiveOrRecentByFingerprint("fp-pg-pool", 60).get().getId());

        store.complete(r1.getId(), "# 告警分析报告\n根因: sqlx PoolTimedOut", Map.of("plan", 1200L, "execute", 3800L), 5000L);

        IncidentReport r2 = store.createRunning("fp-ai-timeout", "manual", List.of("AIAnalysisTimeout"));
        store.complete(r2.getId(), "# 告警分析报告\n根因: 429限流", Map.of("plan", 1000L), 9000L);

        int resolved = store.markResolvedByFingerprint("fp-pg-pool");
        assertEquals(1, resolved);
        assertEquals("RESOLVED", store.findById(r1.getId()).orElseThrow().getAlertStatus());

        IncidentReportStore.LatencyStats stats = store.getLatencyStats();
        assertEquals(2, stats.totalCount());
        assertEquals(2, stats.completedCount());
        assertEquals(7000L, stats.avgMs());
        assertEquals(9000L, stats.p95Ms());

        // Verify disk persistence reload
        IncidentReportStore reloaded = new IncidentReportStore();
        ReflectionTestUtils.setField(reloaded, "storePath", path);
        reloaded.init();
        assertEquals(2, reloaded.listAll().size());

        // Atomic dedup creation & defensive copy check
        IncidentReportStore.CreateOrDedupResult first = reloaded.createIfNotDuplicate("fp-atomic", "webhook", List.of("A1"), 60, false);
        assertFalse(first.deduplicated());
        IncidentReportStore.CreateOrDedupResult dup = reloaded.createIfNotDuplicate("fp-atomic", "webhook", List.of("A1"), 60, false);
        assertTrue(dup.deduplicated());
        assertEquals(first.report().getId(), dup.report().getId());

        // Mutating returned object must NOT mutate internal store
        first.report().setStatus("TAMPERED");
        assertEquals("RUNNING", reloaded.findById(first.report().getId()).orElseThrow().getStatus());

        // Restart recovery: persisted RUNNING report must be marked FAILED on init so future alerts aren't suppressed
        IncidentReportStore afterRestart = new IncidentReportStore();
        ReflectionTestUtils.setField(afterRestart, "storePath", path);
        afterRestart.init();
        IncidentReport recovered = afterRestart.findById(first.report().getId()).orElseThrow();
        assertEquals("FAILED", recovered.getStatus());
        assertTrue(recovered.getErrorMessage().contains("重启"));
    }
}
