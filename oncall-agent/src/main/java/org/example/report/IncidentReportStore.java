package org.example.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 告警分析报告与耗时统计持久化仓库（本地 JSON 存储）
 * - 支持写锁下的原子去重创建；
 * - 服务重启恢复时自动将遗留 RUNNING 任务标记为 FAILED，防止永久僵尸去重；
 * - 所有查询与创建方法均返回防御性深拷贝，杜绝并发序列化脏读。
 */
@Component
public class IncidentReportStore {

    private static final Logger logger = LoggerFactory.getLogger(IncidentReportStore.class);
    private static final int MAX_STORED_REPORTS = 100;

    @Value("${aiops.reports.path:./data/incident-reports.json}")
    private String storePath = "./data/incident-reports.json";

    private final ObjectMapper mapper = new ObjectMapper();
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final LinkedHashMap<String, IncidentReport> reports = new LinkedHashMap<>();

    @PostConstruct
    public void init() {
        if (storePath == null || storePath.isBlank()) return;
        Path path = Paths.get(storePath).normalize();
        if (!Files.exists(path)) {
            logger.info("告警报告仓库初始化完成（空库），路径: {}", path.toAbsolutePath());
            return;
        }
        lock.writeLock().lock();
        try {
            List<IncidentReport> loaded = mapper.readValue(path.toFile(), new TypeReference<List<IncidentReport>>() {});
            reports.clear();
            int recoveredStale = 0;
            String nowStr = Instant.now().toString();
            for (IncidentReport r : loaded) {
                if (r != null && r.getId() != null) {
                    if ("RUNNING".equalsIgnoreCase(r.getStatus())) {
                        r.setStatus("FAILED");
                        r.setErrorMessage("服务重启导致排障任务中断");
                        r.setCompletedAt(nowStr);
                        recoveredStale++;
                    }
                    reports.put(r.getId(), r);
                }
            }
            if (recoveredStale > 0) {
                persist();
                logger.warn("已将 {} 条重启前遗留的 RUNNING 报告标记为 FAILED", recoveredStale);
            }
            logger.info("已恢复 {} 条历史告警分析报告", reports.size());
        } catch (Exception e) {
            logger.warn("加载历史告警报告失败，将以空库启动: {}", e.getMessage());
        } finally {
            lock.writeLock().unlock();
        }
    }

    public IncidentReport createRunning(String fingerprint, String triggerSource, List<String> alertNames) {
        lock.writeLock().lock();
        try {
            return copyOf(createRunningLocked(fingerprint, triggerSource, alertNames));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 写锁保护下的原子查重+创建，彻底消除并发 Webhook 竞态
     */
    public CreateOrDedupResult createIfNotDuplicate(
            String fingerprint,
            String triggerSource,
            List<String> alertNames,
            int dedupWindowSeconds,
            boolean force) {
        lock.writeLock().lock();
        try {
            if (!force) {
                IncidentReport existing = findActiveOrRecentLocked(fingerprint, dedupWindowSeconds);
                if (existing != null) {
                    return new CreateOrDedupResult(copyOf(existing), true);
                }
            }
            IncidentReport created = createRunningLocked(fingerprint, triggerSource, alertNames);
            return new CreateOrDedupResult(copyOf(created), false);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Optional<IncidentReport> findActiveOrRecentByFingerprint(String fingerprint, int dedupWindowSeconds) {
        lock.readLock().lock();
        try {
            IncidentReport found = findActiveOrRecentLocked(fingerprint, dedupWindowSeconds);
            return Optional.ofNullable(found).map(this::copyOf);
        } finally {
            lock.readLock().unlock();
        }
    }

    public void complete(String id, String markdownReport, Map<String, Long> stageDurationsMs, long totalDurationMs) {
        lock.writeLock().lock();
        try {
            IncidentReport r = reports.get(id);
            if (r == null) return;
            r.setStatus("COMPLETED");
            r.setMarkdownReport(markdownReport);
            if (stageDurationsMs != null) {
                r.setStageDurationsMs(new LinkedHashMap<>(stageDurationsMs));
            }
            r.setTotalDurationMs(totalDurationMs);
            r.setCompletedAt(Instant.now().toString());
            persist();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void fail(String id, String errorMessage, long totalDurationMs) {
        lock.writeLock().lock();
        try {
            IncidentReport r = reports.get(id);
            if (r == null) return;
            r.setStatus("FAILED");
            r.setErrorMessage(errorMessage);
            r.setTotalDurationMs(totalDurationMs);
            r.setCompletedAt(Instant.now().toString());
            persist();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public int markResolvedByFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) return 0;
        lock.writeLock().lock();
        try {
            int updated = 0;
            String nowStr = Instant.now().toString();
            for (IncidentReport r : reports.values()) {
                if (fingerprint.equals(r.getFingerprint()) && !"RESOLVED".equalsIgnoreCase(r.getAlertStatus())) {
                    r.setAlertStatus("RESOLVED");
                    r.setResolvedAt(nowStr);
                    updated++;
                }
            }
            if (updated > 0) {
                persist();
            }
            return updated;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<IncidentReport> listAll() {
        lock.readLock().lock();
        try {
            List<IncidentReport> list = new ArrayList<>(reports.size());
            for (IncidentReport r : reports.values()) {
                list.add(copyOf(r));
            }
            list.sort((a, b) -> Long.compare(b.getCreatedAtEpochMs(), a.getCreatedAtEpochMs()));
            return list;
        } finally {
            lock.readLock().unlock();
        }
    }

    public Optional<IncidentReport> findById(String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        lock.readLock().lock();
        try {
            IncidentReport r = reports.get(id);
            return r != null ? Optional.of(copyOf(r)) : Optional.empty();
        } finally {
            lock.readLock().unlock();
        }
    }

    public LatencyStats getLatencyStats() {
        lock.readLock().lock();
        try {
            int total = reports.size();
            List<Long> durations = reports.values().stream()
                    .filter(r -> "COMPLETED".equalsIgnoreCase(r.getStatus()) && r.getTotalDurationMs() > 0)
                    .map(IncidentReport::getTotalDurationMs)
                    .sorted()
                    .toList();
            if (durations.isEmpty()) {
                return new LatencyStats(total, 0, 0L, 0L);
            }
            long sum = 0L;
            for (long d : durations) sum += d;
            long avg = Math.round((double) sum / durations.size());
            int p95Idx = Math.min(durations.size() - 1, (int) Math.ceil(durations.size() * 0.95) - 1);
            long p95 = durations.get(Math.max(0, p95Idx));
            return new LatencyStats(total, durations.size(), avg, p95);
        } finally {
            lock.readLock().unlock();
        }
    }

    private IncidentReport createRunningLocked(String fingerprint, String triggerSource, List<String> alertNames) {
        IncidentReport report = new IncidentReport();
        report.setId("INC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        report.setFingerprint(fingerprint);
        report.setTriggerSource(triggerSource);
        report.setAlertNames(alertNames != null ? new ArrayList<>(alertNames) : new ArrayList<>());
        report.setStatus("RUNNING");
        report.setAlertStatus("FIRING");
        long now = System.currentTimeMillis();
        report.setCreatedAtEpochMs(now);
        report.setCreatedAt(Instant.ofEpochMilli(now).toString());
        reports.put(report.getId(), report);
        trimIfNeeded();
        persist();
        return report;
    }

    private IncidentReport findActiveOrRecentLocked(String fingerprint, int dedupWindowSeconds) {
        if (fingerprint == null || fingerprint.isBlank()) return null;
        long cutoff = System.currentTimeMillis() - Math.max(0, dedupWindowSeconds) * 1000L;
        IncidentReport latest = null;
        for (IncidentReport r : reports.values()) {
            if (!fingerprint.equals(r.getFingerprint())) continue;
            if ("RESOLVED".equalsIgnoreCase(r.getAlertStatus())) continue;
            if ("RUNNING".equalsIgnoreCase(r.getStatus()) || r.getCreatedAtEpochMs() >= cutoff) {
                if (latest == null || r.getCreatedAtEpochMs() > latest.getCreatedAtEpochMs()) {
                    latest = r;
                }
            }
        }
        return latest;
    }

    private IncidentReport copyOf(IncidentReport src) {
        IncidentReport copy = new IncidentReport();
        copy.setId(src.getId());
        copy.setFingerprint(src.getFingerprint());
        copy.setTriggerSource(src.getTriggerSource());
        copy.setAlertNames(src.getAlertNames() != null ? new ArrayList<>(src.getAlertNames()) : new ArrayList<>());
        copy.setStatus(src.getStatus());
        copy.setAlertStatus(src.getAlertStatus());
        copy.setCreatedAtEpochMs(src.getCreatedAtEpochMs());
        copy.setCreatedAt(src.getCreatedAt());
        copy.setCompletedAt(src.getCompletedAt());
        copy.setResolvedAt(src.getResolvedAt());
        copy.setTotalDurationMs(src.getTotalDurationMs());
        copy.setStageDurationsMs(src.getStageDurationsMs() != null ? new LinkedHashMap<>(src.getStageDurationsMs()) : new LinkedHashMap<>());
        copy.setMarkdownReport(src.getMarkdownReport());
        copy.setErrorMessage(src.getErrorMessage());
        return copy;
    }

    private void trimIfNeeded() {
        while (reports.size() > MAX_STORED_REPORTS) {
            String firstKey = reports.keySet().iterator().next();
            reports.remove(firstKey);
        }
    }

    private void persist() {
        if (storePath == null || storePath.isBlank()) return;
        try {
            Path path = Paths.get(storePath).normalize();
            if (path.getParent() != null && !Files.exists(path.getParent())) {
                Files.createDirectories(path.getParent());
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), new ArrayList<>(reports.values()));
        } catch (Exception e) {
            logger.warn("保存告警报告失败: {}", e.getMessage());
        }
    }

    public record CreateOrDedupResult(IncidentReport report, boolean deduplicated) {}

    public record LatencyStats(int totalCount, int completedCount, long avgMs, long p95Ms) {}
}
