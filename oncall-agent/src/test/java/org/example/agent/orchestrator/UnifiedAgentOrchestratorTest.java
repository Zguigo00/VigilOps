package org.example.agent.orchestrator;

import org.example.agent.aiops.PlanExecuteReplanService;
import org.example.agent.chat.AgentRole;
import org.example.agent.chat.ChatReActAgentService;
import org.example.agent.index.KnowledgeIndexAgent;
import org.example.report.IncidentReport;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UnifiedAgentOrchestratorTest {

    @Test
    void routesIndexChatAndAiOpsThroughCompiledStateGraphAndExportsMermaidTopology() throws Exception {
        KnowledgeIndexAgent indexAgent = mock(KnowledgeIndexAgent.class);
        ChatReActAgentService chatService = mock(ChatReActAgentService.class);
        PlanExecuteReplanService aiOpsService = mock(PlanExecuteReplanService.class);

        when(indexAgent.indexFile("doc.md"))
                .thenReturn(new KnowledgeIndexAgent.IndexGraphResult(true, "doc.md", "Title", List.of("postgresql"), 3, 50L, null));
        when(chatService.chat("s1", AgentRole.DBA, "check pg locks")).thenReturn("Found idle in transaction");
        IncidentReport fakeReport = new IncidentReport();
        fakeReport.setId("inc-1");
        fakeReport.setStatus("COMPLETED");
        when(aiOpsService.executeAndRecord("{\"alert\":\"PG\"}", "webhook", null)).thenReturn(fakeReport);

        UnifiedAgentOrchestrator orchestrator = new UnifiedAgentOrchestrator(indexAgent, chatService, aiOpsService);
        orchestrator.init();

        KnowledgeIndexAgent.IndexGraphResult idxRes = orchestrator.dispatchIndex("doc.md");
        assertTrue(idxRes.isSuccess());
        assertEquals(3, idxRes.getChunkCount());

        String chatRes = orchestrator.dispatchChat("s1", AgentRole.DBA, "check pg locks");
        assertEquals("Found idle in transaction", chatRes);

        IncidentReport opsRes = orchestrator.dispatchAiOps("{\"alert\":\"PG\"}", "webhook", null);
        assertEquals("inc-1", opsRes.getId());

        String mermaid = orchestrator.getTopologyMermaid();
        assertTrue(mermaid.contains("route_intent"));
        assertTrue(mermaid.contains("knowledge_index"));
        assertTrue(mermaid.contains("chat_react"));
        assertTrue(mermaid.contains("plan_execute_replan"));
    }
}
