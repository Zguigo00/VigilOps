package org.example.service;

import org.example.config.DocumentChunkConfig;
import org.example.dto.DocumentChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文档语义分片服务
 * 支持：Markdown 多级标题面包屑、段落聚合、超长单段句边界切分、句边界重叠。
 */
@Service
public class DocumentChunkService {

    private static final Logger logger = LoggerFactory.getLogger(DocumentChunkService.class);
    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,6})\\s+(.+)$", Pattern.MULTILINE);
    private static final Pattern SENTENCE_SPLIT_PATTERN = Pattern.compile("(?<=[。！？!?\\n]|\\.\\s)");

    @Autowired
    private DocumentChunkConfig chunkConfig;

    public List<DocumentChunk> chunkDocument(String content, String filePath) {
        int maxSize = chunkConfig != null ? chunkConfig.getMaxSize() : 800;
        int overlap = chunkConfig != null ? chunkConfig.getOverlap() : 100;
        return chunkDocument(content, filePath, maxSize, overlap);
    }

    public List<DocumentChunk> chunkDocument(String content, String filePath, int maxSize, int overlap) {
        List<DocumentChunk> chunks = new ArrayList<>();
        if (content == null || content.trim().isEmpty()) {
            logger.warn("文档内容为空: {}", filePath);
            return chunks;
        }
        int safeMaxSize = Math.max(100, maxSize);
        int safeOverlap = Math.max(0, Math.min(overlap, safeMaxSize / 2));
        String fileName = extractFileName(filePath);

        List<Section> sections = splitByHeadings(content);
        int globalChunkIndex = 0;
        for (Section section : sections) {
            List<DocumentChunk> sectionChunks = chunkSection(section, fileName, globalChunkIndex, safeMaxSize, safeOverlap);
            chunks.addAll(sectionChunks);
            globalChunkIndex += sectionChunks.size();
        }
        logger.debug("文档分片完成: {} (maxSize={}, overlap={}) -> {} 个分片", filePath, safeMaxSize, safeOverlap, chunks.size());
        return chunks;
    }

    private List<Section> splitByHeadings(String content) {
        List<Section> sections = new ArrayList<>();
        Matcher matcher = HEADING_PATTERN.matcher(content);

        Deque<HeadingEntry> headingStack = new ArrayDeque<>();
        int lastEnd = 0;
        String currentBreadcrumb = null;

        while (matcher.find()) {
            if (lastEnd < matcher.start()) {
                String sectionContent = content.substring(lastEnd, matcher.start()).trim();
                if (hasNonHeadingBody(sectionContent)) {
                    sections.add(new Section(currentBreadcrumb, sectionContent, lastEnd));
                }
            }
            int level = matcher.group(1).length();
            String headingText = matcher.group(2).trim();
            while (!headingStack.isEmpty() && headingStack.peek().level >= level) {
                headingStack.pop();
            }
            headingStack.push(new HeadingEntry(level, headingText));
            currentBreadcrumb = buildBreadcrumb(headingStack);
            lastEnd = matcher.start();
        }

        if (lastEnd < content.length()) {
            String sectionContent = content.substring(lastEnd).trim();
            if (hasNonHeadingBody(sectionContent)) {
                sections.add(new Section(currentBreadcrumb, sectionContent, lastEnd));
            }
        }

        if (sections.isEmpty()) {
            sections.add(new Section(null, content.trim(), 0));
        }
        return sections;
    }

    private boolean hasNonHeadingBody(String sectionContent) {
        if (sectionContent == null || sectionContent.isEmpty()) {
            return false;
        }
        String withoutHeadings = HEADING_PATTERN.matcher(sectionContent).replaceAll("").trim();
        return !withoutHeadings.isEmpty();
    }

    private String buildBreadcrumb(Deque<HeadingEntry> stack) {
        List<HeadingEntry> ordered = new ArrayList<>(stack);
        java.util.Collections.reverse(ordered);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) sb.append(" > ");
            sb.append(ordered.get(i).text);
        }
        return sb.toString();
    }

    private List<DocumentChunk> chunkSection(Section section, String fileName, int startChunkIndex, int maxSize, int overlap) {
        List<DocumentChunk> chunks = new ArrayList<>();
        String content = section.content;
        String title = section.title;
        String headerPrefix = buildHeaderPrefix(fileName, title);

        if (content.length() <= maxSize) {
            chunks.add(createChunk(headerPrefix + content, section.startIndex, section.startIndex + content.length(), startChunkIndex, title));
            return chunks;
        }

        int unitLimit = Math.max(50, maxSize - overlap - 2);
        List<String> units = splitIntoBoundedUnits(content, unitLimit);
        StringBuilder currentChunk = new StringBuilder();
        int currentStartIndex = section.startIndex;
        int chunkIndex = startChunkIndex;

        for (String unit : units) {
            if (currentChunk.length() > 0 && currentChunk.length() + unit.length() + 2 > maxSize) {
                String body = currentChunk.toString().trim();
                chunks.add(createChunk(headerPrefix + body, currentStartIndex, currentStartIndex + body.length(), chunkIndex++, title));
                int maxAllowedOverlap = Math.max(0, Math.min(overlap, maxSize - unit.length() - 2));
                String ov = getOverlapText(body, maxAllowedOverlap);
                currentChunk = new StringBuilder(ov);
                if (!ov.isEmpty()) {
                    currentChunk.append("\n");
                }
                currentStartIndex = currentStartIndex + body.length() - ov.length();
            }
            if (currentChunk.length() > 0 && !currentChunk.toString().endsWith("\n")) {
                currentChunk.append("\n\n");
            }
            currentChunk.append(unit);
        }

        if (currentChunk.length() > 0) {
            String body = currentChunk.toString().trim();
            if (!body.isEmpty()) {
                chunks.add(createChunk(headerPrefix + body, currentStartIndex, currentStartIndex + body.length(), chunkIndex, title));
            }
        }
        return chunks;
    }

    private List<String> splitIntoBoundedUnits(String content, int maxSize) {
        List<String> result = new ArrayList<>();
        String[] paragraphs = content.split("\n\n+");
        for (String p : paragraphs) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.length() <= maxSize) {
                result.add(trimmed);
            } else {
                result.addAll(splitOversizedParagraph(trimmed, maxSize));
            }
        }
        return result;
    }

    private List<String> splitOversizedParagraph(String paragraph, int maxSize) {
        List<String> pieces = new ArrayList<>();
        String[] sentences = SENTENCE_SPLIT_PATTERN.split(paragraph);
        StringBuilder buf = new StringBuilder();
        for (String s : sentences) {
            String sent = s.trim();
            if (sent.isEmpty()) continue;
            if (sent.length() > maxSize) {
                if (buf.length() > 0) {
                    pieces.add(buf.toString().trim());
                    buf.setLength(0);
                }
                for (int i = 0; i < sent.length(); i += maxSize) {
                    pieces.add(sent.substring(i, Math.min(i + maxSize, sent.length())).trim());
                }
                continue;
            }
            if (buf.length() > 0 && buf.length() + sent.length() + 1 > maxSize) {
                pieces.add(buf.toString().trim());
                buf.setLength(0);
            }
            if (buf.length() > 0) buf.append(' ');
            buf.append(sent);
        }
        if (buf.length() > 0) {
            pieces.add(buf.toString().trim());
        }
        return pieces;
    }

    private String getOverlapText(String text, int overlapConfig) {
        int overlapSize = Math.min(overlapConfig, text.length());
        if (overlapSize <= 0) return "";
        String tail = text.substring(text.length() - overlapSize);
        int lastSentenceEnd = Math.max(
                tail.lastIndexOf('。'),
                Math.max(tail.lastIndexOf('？'), Math.max(tail.lastIndexOf('！'), tail.lastIndexOf('\n')))
        );
        if (lastSentenceEnd > overlapSize / 2 && lastSentenceEnd + 1 < tail.length()) {
            return tail.substring(lastSentenceEnd + 1).trim();
        }
        return tail.trim();
    }

    private String buildHeaderPrefix(String fileName, String breadcrumb) {
        if (breadcrumb != null && !breadcrumb.isBlank()) {
            return "【文档: " + fileName + " | 章节: " + breadcrumb + "】\n";
        }
        return fileName.isEmpty() ? "" : "【文档: " + fileName + "】\n";
    }

    private String extractFileName(String filePath) {
        if (filePath == null || filePath.isBlank()) return "";
        try {
            var fn = Paths.get(filePath).getFileName();
            return fn != null ? fn.toString() : filePath;
        } catch (Exception e) {
            return filePath;
        }
    }

    private DocumentChunk createChunk(String content, int start, int end, int idx, String title) {
        DocumentChunk chunk = new DocumentChunk(content, start, end, idx);
        chunk.setTitle(title);
        return chunk;
    }

    private record HeadingEntry(int level, String text) {}

    private static class Section {
        final String title;
        final String content;
        final int startIndex;

        Section(String title, String content, int startIndex) {
            this.title = title;
            this.content = content;
            this.startIndex = startIndex;
        }
    }
}
