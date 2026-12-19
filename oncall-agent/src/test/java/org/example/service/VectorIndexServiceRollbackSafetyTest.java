package org.example.service;

import org.example.config.DocumentChunkConfig;
import org.example.dto.DocumentChunk;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class VectorIndexServiceRollbackSafetyTest {

    @Test
    void preservesExistingVectorsWhenNewEmbeddingGenerationFails() {
        LocalVectorStore store = LocalVectorStore.createInMemory();
        store.upsert("old-1", "aiops-docs/pg_pool_and_locks.md", "existing valid content",
                List.of(1.0f, 0.0f), Map.of("_source", "aiops-docs/pg_pool_and_locks.md"));

        VectorEmbeddingService failingEmbed = mock(VectorEmbeddingService.class);
        when(failingEmbed.generateEmbeddings(anyList()))
                .thenThrow(new RuntimeException("429 Throttling.RateQuota"));

        DocumentChunkService chunkService = new DocumentChunkService();
        ReflectionTestUtils.setField(chunkService, "chunkConfig", new DocumentChunkConfig());

        VectorIndexService indexService = new VectorIndexService();
        ReflectionTestUtils.setField(indexService, "localVectorStore", store);
        ReflectionTestUtils.setField(indexService, "embeddingService", failingEmbed);
        ReflectionTestUtils.setField(indexService, "chunkService", chunkService);

        List<DocumentChunk> newChunks = List.of(new DocumentChunk("updated content", 0, 15, 0));
        assertThrows(RuntimeException.class,
                () -> indexService.indexChunks("aiops-docs/pg_pool_and_locks.md", newChunks, Map.of()));

        assertEquals(1, store.size(), "Old document vectors must NOT be erased when new embedding fails");
    }
}
