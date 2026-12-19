package org.example.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class VectorEmbeddingServiceDegradedTest {

    @Test
    void initSucceedsWithoutApiKeyAndFailsLazilyOnCall() {
        VectorEmbeddingService svc = new VectorEmbeddingService();
        ReflectionTestUtils.setField(svc, "apiKey", "");
        ReflectionTestUtils.setField(svc, "model", "text-embedding-v4");

        assertDoesNotThrow(svc::init);
        assertFalse(svc.isConfigured());
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.generateEmbedding("PostgreSQL connection pool timeout"));
        assertTrue(ex.getMessage().contains("DASHSCOPE_API_KEY"));
    }
}
