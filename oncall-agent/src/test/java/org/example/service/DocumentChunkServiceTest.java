package org.example.service;

import org.example.config.DocumentChunkConfig;
import org.example.dto.DocumentChunk;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DocumentChunkServiceTest {

    @Test
    void splitsOversizedSingleParagraphWithinMaxSizeAndPreservesHeadingBreadcrumb() {
        DocumentChunkService service = new DocumentChunkService();
        DocumentChunkConfig cfg = new DocumentChunkConfig();
        cfg.setMaxSize(800);
        cfg.setOverlap(100);
        ReflectionTestUtils.setField(service, "chunkConfig", cfg);

        String longPara = "PostgreSQL连接池超时排查步骤需要检查活跃会话与锁阻塞情况。".repeat(25);
        String md = "# PG 故障排查\n\n## 连接池耗尽\n\n" + longPara;

        List<DocumentChunk> chunks = service.chunkDocument(md, "aiops-docs/pg_pool_and_locks.md", 200, 30);

        assertTrue(chunks.size() >= 3, "Oversized single paragraph must be split into multiple chunks");
        for (DocumentChunk chunk : chunks) {
            assertTrue(chunk.getContent().contains("PG 故障排查 > 连接池耗尽"),
                    "Chunk should preserve heading breadcrumb: " + chunk.getContent());
            assertTrue(chunk.getContent().contains("pg_pool_and_locks.md"),
                    "Chunk should carry source file context");
            String bodyWithoutHeader = chunk.getContent().substring(chunk.getContent().indexOf('\n') + 1);
            assertTrue(bodyWithoutHeader.length() <= 200,
                    "Chunk body must never exceed maxSize=200 even with overlap, actual=" + bodyWithoutHeader.length());
        }
    }

    @Test
    void respectsMaxSizeEvenWhenOverlapIsHalfOfMaxSizeOnDenseText() {
        DocumentChunkService service = new DocumentChunkService();
        ReflectionTestUtils.setField(service, "chunkConfig", new DocumentChunkConfig());
        String dense = "A".repeat(550);
        List<DocumentChunk> chunks = service.chunkDocument("# Dense\n\n" + dense, "dense.md", 200, 100);
        assertTrue(chunks.size() >= 4);
        for (DocumentChunk chunk : chunks) {
            String body = chunk.getContent().substring(chunk.getContent().indexOf('\n') + 1);
            assertTrue(body.length() <= 200, "Dense chunk body exceeded maxSize=200: " + body.length());
        }
    }
}
