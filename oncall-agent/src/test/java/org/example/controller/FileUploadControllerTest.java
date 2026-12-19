package org.example.controller;

import org.example.agent.index.KnowledgeIndexAgent;
import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.config.FileUploadConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FileUploadControllerTest {

    @Test
    void rejectsPathTraversalUploadAndResolvesRelativeDocsDirToCanonicalAbsolutePath(@TempDir Path tempDir) throws Exception {
        FileUploadController controller = new FileUploadController();
        FileUploadConfig cfg = new FileUploadConfig();
        cfg.setPath(tempDir.toString());
        cfg.setAllowedExtensions("txt,md");

        UnifiedAgentOrchestrator orchestrator = mock(UnifiedAgentOrchestrator.class);
        when(orchestrator.dispatchIndex(anyString()))
                .thenReturn(new KnowledgeIndexAgent.IndexGraphResult(true, "x.md", "T", List.of(), 2, 10L, null));

        ReflectionTestUtils.setField(controller, "fileUploadConfig", cfg);
        ReflectionTestUtils.setField(controller, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(controller, "docsDir", "./nonexistent-dir");

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        // 1. Path traversal upload must be rejected with 400
        MockMultipartFile evil = new MockMultipartFile("file", "../../evil.md", "text/markdown", "bad".getBytes());
        mockMvc.perform(multipart("/api/upload").file(evil))
                .andExpect(status().isBadRequest());
        verify(orchestrator, never()).dispatchIndex(anyString());

        // 2. Bulk import from fallback ../aiops-docs must pass canonical absolute paths without ".."
        mockMvc.perform(post("/api/knowledge/import-docs"))
                .andExpect(status().isOk());

        ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
        verify(orchestrator, times(6)).dispatchIndex(pathCaptor.capture());
        for (String passedPath : pathCaptor.getAllValues()) {
            assertFalse(passedPath.contains(".."), "Imported path must be normalized absolute without '..': " + passedPath);
        }
    }
}
