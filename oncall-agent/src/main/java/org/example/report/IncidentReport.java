package org.example.report;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class IncidentReport {
    private String id;
    private String fingerprint;
    private String triggerSource; // manual | webhook | probe
    private List<String> alertNames = new ArrayList<>();
    private String status; // RUNNING | COMPLETED | FAILED
    private String alertStatus; // FIRING | RESOLVED
    private long createdAtEpochMs;
    private String createdAt;
    private String completedAt;
    private String resolvedAt;
    private long totalDurationMs;
    private Map<String, Long> stageDurationsMs = new LinkedHashMap<>();
    private String markdownReport;
    private String errorMessage;
}
