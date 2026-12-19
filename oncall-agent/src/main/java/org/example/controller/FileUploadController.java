package org.example.controller;

import org.example.agent.index.KnowledgeIndexAgent;
import org.example.agent.orchestrator.UnifiedAgentOrchestrator;
import org.example.config.FileUploadConfig;
import org.example.dto.FileUploadRes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

@RestController
public class FileUploadController {

    private static final Logger logger = LoggerFactory.getLogger(FileUploadController.class);

    @Autowired
    private FileUploadConfig fileUploadConfig;

    @Autowired
    private UnifiedAgentOrchestrator orchestrator;

    @Value("${rag.eval.docs-dir:./aiops-docs}")
    private String docsDir;

    @PostMapping(value = "/api/upload", consumes = "multipart/form-data")
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("文件不能为空"));
        }

        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || originalFilename.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("文件名不能为空"));
        }
        if (originalFilename.contains("..") || originalFilename.contains("/") || originalFilename.contains("\\")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("非法文件名（禁止路径穿越字符）"));
        }

        String fileExtension = getFileExtension(originalFilename);
        if (!isAllowedExtension(fileExtension)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ApiResponse.error("不支持的文件格式，仅支持: " + fileUploadConfig.getAllowedExtensions()));
        }

        try {
            Path uploadDir = Paths.get(fileUploadConfig.getPath()).toAbsolutePath().normalize();
            if (!Files.exists(uploadDir)) {
                Files.createDirectories(uploadDir);
            }

            Path filePath = uploadDir.resolve(originalFilename).normalize();
            if (!filePath.startsWith(uploadDir)) {
                return ResponseEntity.badRequest().body(ApiResponse.error("非法目标路径"));
            }

            if (Files.exists(filePath)) {
                Files.delete(filePath);
            }
            Files.copy(file.getInputStream(), filePath);
            logger.info("文件上传成功: {}", filePath);

            KnowledgeIndexAgent.IndexGraphResult indexRes = orchestrator.dispatchIndex(filePath.toString());
            if (!indexRes.isSuccess()) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(ApiResponse.error("文件已保存但向量索引失败: " + indexRes.getError()));
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("file", new FileUploadRes(originalFilename, filePath.toString(), file.getSize()));
            data.put("indexResult", indexRes);
            return ResponseEntity.ok(ApiResponse.success(data));

        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("文件上传失败: " + e.getMessage()));
        }
    }

    /**
     * 一键批量导入 aiops-docs/ 下的全部运维手册（走 KnowledgeIndexAgent 图工作流）
     */
    @PostMapping("/api/knowledge/import-docs")
    public ResponseEntity<ApiResponse<Map<String, Object>>> importBuiltInDocs() {
        Path dir = resolveDocsDir();
        if (!Files.isDirectory(dir)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("未找到示例文档目录: " + dir));
        }
        List<KnowledgeIndexAgent.IndexGraphResult> results = new ArrayList<>();
        int successCount = 0;
        int totalChunks = 0;
        try (var stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path f : files) {
                KnowledgeIndexAgent.IndexGraphResult res = orchestrator.dispatchIndex(f.toString());
                results.add(res);
                if (res.isSuccess()) {
                    successCount++;
                    totalChunks += res.getChunkCount();
                }
            }
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("读取文档目录失败: " + e.getMessage()));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("docsDir", dir.toAbsolutePath().toString());
        summary.put("totalFiles", results.size());
        summary.put("successCount", successCount);
        summary.put("totalChunks", totalChunks);
        summary.put("details", results);
        return ResponseEntity.ok(ApiResponse.success(summary));
    }

    private Path resolveDocsDir() {
        Path configured = Paths.get(docsDir).toAbsolutePath().normalize();
        if (Files.isDirectory(configured)) return configured;
        Path parentFallback = Paths.get("..", "aiops-docs").toAbsolutePath().normalize();
        return Files.isDirectory(parentFallback) ? parentFallback : configured;
    }

    public static class ApiResponse<T> {
        private int code;
        private String message;
        private T data;

        public static <T> ApiResponse<T> success(T data) {
            ApiResponse<T> r = new ApiResponse<>();
            r.code = 200;
            r.message = "success";
            r.data = data;
            return r;
        }

        public static <T> ApiResponse<T> error(String msg) {
            ApiResponse<T> r = new ApiResponse<>();
            r.code = 500;
            r.message = msg;
            return r;
        }

        public int getCode() { return code; }
        public void setCode(int code) { this.code = code; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public T getData() { return data; }
        public void setData(T data) { this.data = data; }
    }

    private String getFileExtension(String filename) {
        int lastIndexOf = filename.lastIndexOf('.');
        if (lastIndexOf == -1) return "";
        return filename.substring(lastIndexOf + 1).toLowerCase(Locale.ROOT);
    }

    private boolean isAllowedExtension(String extension) {
        String allowedExtensions = fileUploadConfig.getAllowedExtensions();
        if (allowedExtensions == null || allowedExtensions.isEmpty()) return false;
        return Arrays.asList(allowedExtensions.split(",")).contains(extension.toLowerCase(Locale.ROOT));
    }
}
