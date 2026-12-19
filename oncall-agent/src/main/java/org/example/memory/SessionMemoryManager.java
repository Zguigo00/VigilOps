package org.example.memory;

import org.example.agent.chat.AgentRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 结构化多轮会话记忆管理器
 * - 维护标准 Spring AI List<Message>（UserMessage + AssistantMessage）滑动窗口；
 * - 同一 sessionId 跨角色切换时共享上下文（每条助手回复带角色标签）；
 * - 支持 TTL 定时过期淘汰与 ReentrantLock 线程安全读写。
 */
@Component
public class SessionMemoryManager {

    private static final Logger logger = LoggerFactory.getLogger(SessionMemoryManager.class);

    private final int maxWindowPairs;
    private final long ttlMillis;
    private final Map<String, SessionBucket> sessions = new ConcurrentHashMap<>();

    public SessionMemoryManager(
            @Value("${chat.session.max-window-pairs:6}") int maxWindowPairs,
            @Value("${chat.session.ttl-minutes:120}") long ttlMinutes) {
        this.maxWindowPairs = Math.max(1, maxWindowPairs);
        this.ttlMillis = Math.max(0, ttlMinutes) * 60_000L;
    }

    public String ensureSessionId(String sessionId) {
        return (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId.trim();
    }

    public List<Message> getMessages(String sessionId) {
        SessionBucket bucket = sessions.get(sessionId);
        if (bucket == null) {
            return Collections.emptyList();
        }
        return bucket.snapshotMessages();
    }

    public void appendTurn(String sessionId, AgentRole role, String userQuestion, String assistantAnswer) {
        String sid = ensureSessionId(sessionId);
        SessionBucket bucket = sessions.computeIfAbsent(sid, SessionBucket::new);
        AgentRole effectiveRole = role != null ? role : AgentRole.GENERAL;
        String taggedAnswer = "[" + effectiveRole.name() + "] " + (assistantAnswer == null ? "" : assistantAnswer);
        bucket.append(userQuestion, taggedAnswer, maxWindowPairs);
    }

    public boolean clear(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        SessionBucket bucket = sessions.get(sessionId);
        if (bucket == null) return false;
        bucket.clear();
        return true;
    }

    public Optional<SessionSummary> getSessionSummary(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        SessionBucket bucket = sessions.get(sessionId);
        if (bucket == null) return Optional.empty();
        return Optional.of(bucket.summary());
    }

    @Scheduled(fixedDelay = 300_000L)
    public int evictExpiredSessions() {
        long now = System.currentTimeMillis();
        int removed = 0;
        for (Map.Entry<String, SessionBucket> entry : sessions.entrySet()) {
            if (now - entry.getValue().lastActiveTime > ttlMillis) {
                if (sessions.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            logger.info("已清理 {} 个过期会话", removed);
        }
        return removed;
    }

    void forceLastActiveMillis(String sessionId, long epochMillis) {
        SessionBucket b = sessions.get(sessionId);
        if (b != null) {
            b.lastActiveTime = epochMillis;
        }
    }

    public record SessionSummary(String sessionId, int messagePairCount, long createTime, long lastActiveTime) {}

    private static class SessionBucket {
        final String sessionId;
        final long createTime;
        volatile long lastActiveTime;
        final List<Message> messages = new ArrayList<>();
        final ReentrantLock lock = new ReentrantLock();

        SessionBucket(String sessionId) {
            this.sessionId = sessionId;
            this.createTime = System.currentTimeMillis();
            this.lastActiveTime = this.createTime;
        }

        void append(String userText, String assistantText, int maxPairs) {
            lock.lock();
            try {
                messages.add(new UserMessage(userText));
                messages.add(new AssistantMessage(assistantText));
                int maxMessages = maxPairs * 2;
                while (messages.size() > maxMessages) {
                    messages.remove(0);
                    if (!messages.isEmpty()) {
                        messages.remove(0);
                    }
                }
                lastActiveTime = System.currentTimeMillis();
            } finally {
                lock.unlock();
            }
        }

        List<Message> snapshotMessages() {
            lock.lock();
            try {
                lastActiveTime = System.currentTimeMillis();
                return new ArrayList<>(messages);
            } finally {
                lock.unlock();
            }
        }

        void clear() {
            lock.lock();
            try {
                messages.clear();
                lastActiveTime = System.currentTimeMillis();
            } finally {
                lock.unlock();
            }
        }

        SessionSummary summary() {
            lock.lock();
            try {
                return new SessionSummary(sessionId, messages.size() / 2, createTime, lastActiveTime);
            } finally {
                lock.unlock();
            }
        }
    }
}
