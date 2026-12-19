package org.example.controller;

import org.example.rag.RagEvaluationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/rag")
public class RagEvalController {

    private final RagEvaluationService evaluationService;

    public RagEvalController(RagEvaluationService evaluationService) {
        this.evaluationService = evaluationService;
    }

    @PostMapping("/evaluate")
    public ResponseEntity<Map<String, Object>> evaluate(@RequestBody(required = false) RagEvaluationService.EvalRequest request) {
        try {
            RagEvaluationService.EvalReport report = evaluationService.evaluate(request);
            return ResponseEntity.ok(Map.of("code", 200, "message", "success", "data", report));
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", 500);
            err.put("message", e.getMessage());
            return ResponseEntity.internalServerError().body(err);
        }
    }

    @GetMapping("/evaluate/latest")
    public ResponseEntity<Map<String, Object>> getLatest() {
        return evaluationService.getLatestReport()
                .map(r -> ResponseEntity.ok(Map.<String, Object>of("code", 200, "message", "success", "data", r)))
                .orElseGet(() -> ResponseEntity.ok(Map.of("code", 404, "message", "尚无历史评测报告，请先调用 POST /api/rag/evaluate")));
    }
}
