package org.example.mcp.security;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 严格只读 SQL 安全守卫
 * 仅允许单条 SELECT / SHOW / EXPLAIN / WITH(只读) 查询：
 * - 拦截一切 DML/DDL/导出/多语句；
 * - 拦截 MySQL 条件注释 (/*!)、# 注释与单引号内反斜杠转义绕过；
 * - 拦截 PostgreSQL / MySQL 危险管理与文件/延时函数；
 * - 返回剥离注释后的安全 SQL 供 JDBC 执行。
 */
@Component
public class ReadOnlySqlGuard {

    private static final Set<String> ALLOWED_PREFIXES = Set.of("SELECT", "SHOW", "EXPLAIN", "WITH");

    private static final Set<String> FORBIDDEN_KEYWORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "TRUNCATE", "CREATE",
            "GRANT", "REVOKE", "COPY", "CALL", "EXEC", "EXECUTE", "MERGE",
            "REPLACE", "INTO", "LOCK", "VACUUM", "SET", "DO", "REINDEX", "CLUSTER",
            "OUTFILE", "DUMPFILE",
            // PostgreSQL & MySQL dangerous admin / file / network / DoS functions
            "PG_TERMINATE_BACKEND", "PG_CANCEL_BACKEND", "PG_READ_FILE", "PG_READ_BINARY_FILE",
            "PG_LS_DIR", "PG_STAT_FILE", "LO_IMPORT", "LO_EXPORT", "DBLINK", "DBLINK_EXEC",
            "PG_SLEEP", "SLEEP", "LOAD_FILE", "BENCHMARK"
    );

    private static final Pattern WORD_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public ValidationResult validate(String rawSql) {
        if (rawSql == null || rawSql.trim().isEmpty()) {
            return ValidationResult.reject("SQL 不能为空");
        }

        String normalized = rawSql.trim();
        if (normalized.contains("/*!")) {
            return ValidationResult.reject("禁止 MySQL 条件执行注释 (/*!)");
        }

        SanitizeOutcome outcome = sanitizeCommentsAndStrings(normalized);
        if (outcome.error != null) {
            return ValidationResult.reject(outcome.error);
        }

        String sanitized = outcome.forKeywordScan.trim();
        if (sanitized.isEmpty()) {
            return ValidationResult.reject("SQL 无有效可执行内容");
        }

        String withoutTrailingSemi = sanitized.endsWith(";")
                ? sanitized.substring(0, sanitized.length() - 1).trim()
                : sanitized;
        if (withoutTrailingSemi.contains(";")) {
            return ValidationResult.reject("禁止多语句执行（检测到非法分号）");
        }

        Matcher matcher = WORD_PATTERN.matcher(withoutTrailingSemi);
        if (!matcher.find()) {
            return ValidationResult.reject("无法解析 SQL 关键字");
        }

        String firstKeyword = matcher.group().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PREFIXES.contains(firstKeyword)) {
            return ValidationResult.reject("仅允许只读语句（SELECT/SHOW/EXPLAIN/WITH），已拒绝: " + firstKeyword);
        }

        Matcher allWords = WORD_PATTERN.matcher(withoutTrailingSemi);
        while (allWords.find()) {
            String token = allWords.group().toUpperCase(Locale.ROOT);
            if (FORBIDDEN_KEYWORDS.contains(token)) {
                return ValidationResult.reject("检测到禁止的写操作或危险函数/关键字: " + token);
            }
        }

        String cleanSql = outcome.withoutComments.trim();
        if (cleanSql.endsWith(";")) {
            cleanSql = cleanSql.substring(0, cleanSql.length() - 1).trim();
        }
        return ValidationResult.allow(cleanSql);
    }

    private SanitizeOutcome sanitizeCommentsAndStrings(String sql) {
        StringBuilder scanBuf = new StringBuilder(sql.length());
        StringBuilder execBuf = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;

        while (i < len) {
            char c = sql.charAt(i);
            // MySQL # 单行注释直接拒绝（防跨方言解析差异）
            if (c == '#') {
                return new SanitizeOutcome(null, null, "禁止使用 # 注释符");
            }
            // -- 单行注释
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                scanBuf.append(' ');
                execBuf.append(' ');
                continue;
            }
            // /* ... */ 块注释
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                if (i + 1 >= len) {
                    return new SanitizeOutcome(null, null, "检测到未闭合的块注释");
                }
                i += 2;
                scanBuf.append(' ');
                execBuf.append(' ');
                continue;
            }
            // 单引号字符串字面量（禁止反斜杠转义，消除 MySQL \' 与 PG 标准引号解析差异）
            if (c == '\'') {
                int start = i;
                i++;
                boolean closed = false;
                while (i < len) {
                    char sc = sql.charAt(i);
                    if (sc == '\\') {
                        return new SanitizeOutcome(null, null, "字符串字面量中禁止使用反斜杠转义符");
                    }
                    if (sc == '\'' && i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    if (sc == '\'') {
                        i++;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    return new SanitizeOutcome(null, null, "检测到未闭合的字符串引号");
                }
                scanBuf.append(" '' ");
                execBuf.append(sql, start, i);
                continue;
            }
            scanBuf.append(c);
            execBuf.append(c);
            i++;
        }
        return new SanitizeOutcome(scanBuf.toString(), execBuf.toString(), null);
    }

    private record SanitizeOutcome(String forKeywordScan, String withoutComments, String error) {}

    public record ValidationResult(boolean valid, String reason, String normalizedSql) {
        public static ValidationResult allow(String normalizedSql) {
            return new ValidationResult(true, null, normalizedSql);
        }

        public static ValidationResult reject(String reason) {
            return new ValidationResult(false, reason, null);
        }
    }
}
