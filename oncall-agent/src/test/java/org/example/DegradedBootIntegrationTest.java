package org.example;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.config.import=",
                "spring.ai.dashscope.api-key=",
                "dashscope.api.key=",
                "spring.ai.mcp.client.enabled=false",
                "milvus.enabled=false",
                "local.vector-store.path=${java.io.tmpdir}/oncall-degraded-vectors.json",
                "aiops.reports.path=${java.io.tmpdir}/oncall-degraded-reports.json",
                "rag.eval.report-path=${java.io.tmpdir}/oncall-degraded-eval.json"
        }
)
class DegradedBootIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void bootsCleanlyWithoutDashScopeKeyAndServesHealthTopologyAndOfflineEval() {
        ResponseEntity<String> health = restTemplate.getForEntity("/api/health", String.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        assertNotNull(health.getBody());
        assertTrue(health.getBody().contains("\"dashscopeConfigured\":false"));

        ResponseEntity<String> topo = restTemplate.getForEntity("/api/graph/topology", String.class);
        assertEquals(HttpStatus.OK, topo.getStatusCode());
        assertTrue(topo.getBody().contains("route_intent"));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> eval = restTemplate.postForEntity(
                "/api/rag/evaluate",
                new HttpEntity<>("{\"mode\":\"lexical\"}", headers),
                String.class
        );
        assertEquals(HttpStatus.OK, eval.getStatusCode());
        assertTrue(eval.getBody().contains("\"offline-lexical\""));
        assertTrue(eval.getBody().contains("\"passedTarget85\":true"));
    }
}
