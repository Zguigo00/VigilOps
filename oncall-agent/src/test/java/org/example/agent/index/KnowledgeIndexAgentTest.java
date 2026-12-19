package org.example.agent.index;

import org.example.config.DocumentChunkConfig;
import org.example.service.DocumentChunkService;
import org.example.service.LocalVectorStore;
import org.example.service.VectorEmbeddingService;
import org.example.service.VectorIndexService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class KnowledgeIndexAgentTest {

    @Test
    void runsFourNodeStateGraphAndExtractsTagsAndStoresChunks(@TempDir Path tempDir) throws Exception {
        Path doc = tempDir.resolve("pg_pool_and_locks.md");
        Files.writeString(doc,
                "# PostgreSQL 连接池耗尽排查\n\n" +
                "## 排查步骤\n\n" +
                "Rust rust-approval-api 出现 sqlx::Error::PoolTimedOut 时，检查 pg_stat_activity 中 idle in transaction。\n");

        DocumentChunkService chunkService = new DocumentChunkService();
        DocumentChunkConfig cfg = new DocumentChunkConfig();
        ReflectionTestUtils.setField(chunkService, "chunkConfig", cfg);

        VectorEmbeddingService mockEmbed = mock(VectorEmbeddingService.class);
        when(mockEmbed.generateEmbeddings(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            return texts.stream().map(t -> List.of(0.5f, 0.5f, 0.5f, 0.5f)).toList();
        });

        LocalVectorStore store = LocalVectorStore.createInMemory();
        VectorIndexService indexService = new VectorIndexService();
        ReflectionTestUtils.setField(indexService, "localVectorStore", store);
        ReflectionTestUtils.setField(indexService, "embeddingService", mockEmbed);
        ReflectionTestUtils.setField(indexService, "chunkService", chunkService);

        KnowledgeIndexAgent agent = new KnowledgeIndexAgent(chunkService, indexService);
        agent.init();

        KnowledgeIndexAgent.IndexGraphResult res = agent.indexFile(doc.toString());

        assertTrue(res.isSuccess(), "Expected graph indexing success, error=" + res.getError());
        assertEquals("PostgreSQL 连接池耗尽排查", res.getTitle());
        assertTrue(res.getTags().contains("postgresql"));
        assertTrue(res.getChunkCount() >= 1);
        assertEquals(res.getChunkCount(), store.size());
        assertTrue(agent.getGraphRepresentation().contains("load_and_validate"));
        assertTrue(agent.getGraphRepresentation().contains("batch_embed_and_store"));
    }

    @Test
    void rejectsPathTraversalInput() {
        DocumentChunkService chunkService = new DocumentChunkService();
        VectorIndexService indexService = new VectorIndexService();
        KnowledgeIndexAgent agent = new KnowledgeIndexAgent(chunkService, indexService);
        agent.init();

        KnowledgeIndexAgent.IndexGraphResult res = agent.indexFile("../../evil.md");
        assertFalse(res.isSuccess());
        assertNotNull(res.getError());
    }
}
