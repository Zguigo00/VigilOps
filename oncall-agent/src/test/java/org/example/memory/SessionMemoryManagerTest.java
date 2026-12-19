package org.example.memory;

import org.example.agent.chat.AgentRole;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SessionMemoryManagerTest {

    @Test
    void maintainsSixPairSlidingWindowAndSharesHistoryAcrossRoleSwitch() {
        SessionMemoryManager manager = new SessionMemoryManager(6, 120);

        for (int i = 1; i <= 8; i++) {
            AgentRole role = (i % 2 == 0) ? AgentRole.DBA : AgentRole.SRE;
            manager.appendTurn("s1", role, "问题 " + i, "回答 " + i);
        }

        List<Message> msgs = manager.getMessages("s1");
        assertEquals(12, msgs.size(), "Window must keep at most 6 pairs (12 messages)");
        assertEquals("问题 3", msgs.get(0).getText());
        assertTrue(msgs.get(1).getText().contains("[SRE]"));
        assertTrue(msgs.get(3).getText().contains("[DBA]"));

        assertTrue(manager.getSessionSummary("s1").isPresent());
        assertEquals(6, manager.getSessionSummary("s1").get().messagePairCount());

        assertTrue(manager.clear("s1"));
        assertTrue(manager.getMessages("s1").isEmpty());
    }

    @Test
    void evictsExpiredSessionsBasedOnTtl() {
        SessionMemoryManager manager = new SessionMemoryManager(6, 0);
        manager.appendTurn("expired-session", AgentRole.GENERAL, "hi", "hello");
        // Backdate lastActiveMs to guarantee expiration
        manager.forceLastActiveMillis("expired-session", System.currentTimeMillis() - 10_000L);

        int evicted = manager.evictExpiredSessions();
        assertEquals(1, evicted);
        assertTrue(manager.getSessionSummary("expired-session").isEmpty());
    }
}
