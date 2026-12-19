package org.example.mcp.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ReadOnlySqlGuardTest {

    private final ReadOnlySqlGuard guard = new ReadOnlySqlGuard();

    @Test
    void allowsValidReadOnlyStatements() {
        assertTrue(guard.validate("SELECT pid, state, query FROM pg_stat_activity LIMIT 10").valid());
        assertTrue(guard.validate("SHOW PROCESSLIST").valid());
        assertTrue(guard.validate("EXPLAIN SELECT * FROM project_reviews WHERE status = 'ANALYZING'").valid());
        assertTrue(guard.validate("WITH active AS (SELECT * FROM project_reviews) SELECT count(*) FROM active;").valid());
        assertTrue(guard.validate("SELECT * FROM project_reviews WHERE title = 'DELETE DROP UPDATE test'").valid());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "DELETE FROM project_reviews",
            "UPDATE project_reviews SET status = 'DONE'",
            "INSERT INTO project_reviews VALUES (1)",
            "DROP TABLE project_reviews",
            "ALTER TABLE project_reviews ADD COLUMN x int",
            "TRUNCATE TABLE project_reviews",
            "SELECT 1; DROP TABLE project_reviews",
            "SELECT 1 /* ; */ ; DELETE FROM project_reviews",
            "WITH d AS (DELETE FROM project_reviews RETURNING *) SELECT * FROM d",
            "SELECT * INTO temp_leak FROM project_reviews",
            "COPY project_reviews TO '/tmp/out.csv'",
            "SELECT 'a\\' '; DELETE FROM project_reviews # '",
            "SELECT 1 /*!50000 INTO OUTFILE '/tmp/pwn' */",
            "SELECT pg_terminate_backend(4109)",
            "SELECT pg_cancel_backend(4109)",
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT lo_export(12345, '/tmp/x')",
            "SELECT dblink_exec('host=127.0.0.1', 'DROP TABLE x')",
            "SELECT pg_sleep(30)",
            "SELECT load_file('/etc/passwd')",
            "SELECT benchmark(10000000, md5('a'))"
    })
    void rejectsMutatingOrMultiStatementSql(String sql) {
        ReadOnlySqlGuard.ValidationResult res = guard.validate(sql);
        assertFalse(res.valid(), "Expected rejected: " + sql);
        assertNotNull(res.reason());
    }
}
