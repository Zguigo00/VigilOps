package org.example.agent.chat;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import org.example.memory.SessionMemoryManager;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ChatReActAgentServiceOptionsTest {

    @Test
    void disablesParallelToolCallsForDashScopeStreamingCompatibility() {
        ChatReActAgentService svc = new ChatReActAgentService(
                mock(McpToolManager.class),
                new SessionMemoryManager(6, 120)
        );
        ReflectionTestUtils.setField(svc, "chatModelName", "qwen-plus");

        DashScopeChatOptions opts = svc.buildChatOptions(0.25, 4000);

        assertEquals("qwen-plus", opts.getModel());
        assertEquals(Boolean.FALSE, opts.getParallelToolCalls(),
                "parallelToolCalls must be false to prevent DashScopeAiStreamFunctionCallingHelper.merge() exception");
    }
}
