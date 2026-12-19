package org.example.rag;

import org.example.config.DocumentChunkConfig;
import org.example.service.DocumentChunkService;
import org.example.service.VectorEmbeddingService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RagEvaluationServiceTest {

    @Test
    void offlineLexicalSweepReaches85PercentStrictHitAndPersistsReport(@TempDir Path tempDir) {
        DocumentChunkService chunkService = new DocumentChunkService();
        DocumentChunkConfig cfg = new DocumentChunkConfig();
        ReflectionTestUtils.setField(chunkService, "chunkConfig", cfg);

        VectorEmbeddingService embeddingService = new VectorEmbeddingService();
        ReflectionTestUtils.setField(embeddingService, "apiKey", "");
        ReflectionTestUtils.setField(embeddingService, "model", "text-embedding-v4");
        embeddingService.init();

        RagEvaluationService evalService = new RagEvaluationService(chunkService, embeddingService);
        ReflectionTestUtils.setField(evalService, "docsDir", "../aiops-docs");
        ReflectionTestUtils.setField(evalService, "reportPath", tempDir.resolve("rag-eval-report.json").toString());

        RagEvaluationService.EvalRequest req = new RagEvaluationService.EvalRequest(
                List.of(400, 600, 800, 1000),
                List.of(1, 3, 5),
                100,
                "lexical"
        );

        RagEvaluationService.EvalReport report = evalService.evaluate(req);

        assertEquals("offline-lexical", report.getEmbeddingMode());
        assertEquals(24, report.getTotalQueries());
        assertEquals(6, report.getTotalDocs());
        assertEquals(12, report.getGridResults().size());
        assertNotNull(report.getBestConfig());
        assertTrue(report.isPassedTarget85(),
                "Best StrictHit@K should be >= 0.85, got: " + report.getBestConfig().getStrictHitRate());

        Optional<RagEvaluationService.EvalReport> reloaded = evalService.getLatestReport();
        assertTrue(reloaded.isPresent());
        assertEquals(report.getBestConfig().getChunkSize(), reloaded.get().getBestConfig().getChunkSize());
        assertEquals(report.getBestConfig().getTopK(), reloaded.get().getBestConfig().getTopK());
    }

    @Test
    void compositeScorePenalizesBloatedTopKAndChunkSizeOnTiedAccuracy() {
        double score800Top3 = RagEvaluationService.computeCompositeScore(0.92, 0.90, 0.95, 3, 800);
        double score1000Top5 = RagEvaluationService.computeCompositeScore(0.92, 0.90, 0.95, 5, 1000);
        assertTrue(score800Top3 > score1000Top5,
                "Smaller topK/chunkSize must win on tied accuracy/MRR to avoid context noise");
    }
}
