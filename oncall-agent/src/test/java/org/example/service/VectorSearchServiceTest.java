package org.example.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VectorSearchServiceTest {

    @Test
    void hybridSearchPromotesExactErrorTokenAndFiltersLowScoreNoise() {
        LocalVectorStore store = LocalVectorStore.createInMemory();
        List<Float> baseVec = List.of(1.0f, 0.0f, 0.0f, 0.0f);
        List<Float> noiseVec = List.of(0.0f, 1.0f, 0.0f, 0.0f);

        store.upsert("c1", "aiops-docs/doc1.md", "常规系统监控说明与巡检规范", baseVec,
                Map.of("_file_name", "doc1.md"));
        store.upsert("c2", "aiops-docs/pg_pool_and_locks.md",
                "Rust sqlx::Error::PoolTimedOut 排查：检查 pg_stat_activity 的 idle in transaction 会话",
                baseVec, Map.of("_file_name", "pg_pool_and_locks.md"));
        store.upsert("c3", "aiops-docs/noise.md", "完全无关的天气与节假日安排", noiseVec,
                Map.of("_file_name", "noise.md"));

        List<VectorSearchService.SearchResult> results =
                store.searchHybrid(baseVec, "sqlx::Error::PoolTimedOut pg_stat_activity", 3, 0.25f, 0.20f);

        assertEquals(2, results.size(), "Low-score orthogonal noise chunk should be filtered out");
        assertEquals("c2", results.get(0).getId(), "Exact technical token match must rank #1 via hybrid boost");
        assertTrue(results.get(0).getScore() > results.get(1).getScore());

        // Verify dedup replacement by source
        int deleted = store.deleteBySource("aiops-docs/pg_pool_and_locks.md");
        assertEquals(1, deleted);
        assertEquals(2, store.size());
    }
}
