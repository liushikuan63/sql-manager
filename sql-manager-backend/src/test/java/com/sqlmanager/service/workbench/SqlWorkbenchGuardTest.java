package com.sqlmanager.service.workbench;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlWorkbenchGuardTest {

    @Test
    void allowsReadOnlySelectWithDefaultBounds() {
        SqlWorkbenchGuard.GuardDecision d = SqlWorkbenchGuard.validate(
                "-- comment\nSELECT id, name FROM users WHERE id > 10;", false, null, null, false);
        assertTrue(d.readOnly);
        assertEquals("SELECT", d.statementType);
        assertEquals(SqlWorkbenchGuard.DEFAULT_MAX_ROWS, d.maxRows);
        assertEquals(SqlWorkbenchGuard.DEFAULT_TIMEOUT_SECONDS, d.timeoutSeconds);
    }

    @Test
    void capsMaxRowsAndTimeout() {
        SqlWorkbenchGuard.GuardDecision d = SqlWorkbenchGuard.validate(
                "SELECT * FROM orders", false, 999999, 999, false);
        assertEquals(SqlWorkbenchGuard.HARD_MAX_ROWS, d.maxRows);
        assertEquals(SqlWorkbenchGuard.HARD_TIMEOUT_SECONDS, d.timeoutSeconds);
    }

    @Test
    void blocksWriteWhenAllowWriteIsFalse() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("UPDATE users SET name = 'a' WHERE id = 1", false, null, null, false));
        assertTrue(err.getMessage().contains("allowWrite=true"));
    }

    @Test
    void allowsBoundedUpdateWhenAllowWriteIsTrue() {
        SqlWorkbenchGuard.GuardDecision d = SqlWorkbenchGuard.validate(
                "UPDATE users SET name = 'a' WHERE id = 1", true, null, null, false);
        assertFalse(d.readOnly);
        assertEquals("UPDATE", d.statementType);
    }

    @Test
    void blocksDeleteOrUpdateWithoutWhereEvenWithAllowWrite() {
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("DELETE FROM users", true, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("UPDATE users SET status = 0 WHERE 1=1", true, null, null, false));
    }

    @Test
    void blocksDropTruncateAndStackedMultiStatements() {
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("DROP TABLE users", true, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("TRUNCATE TABLE users", true, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("SELECT 1; DELETE FROM users WHERE id = 1", true, null, null, false));
    }

    @Test
    void blocksConditionalCommentsExplainWritePragmaAndCteDeleteWithoutWhere() {
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("/*!50000 DELETE FROM users WHERE id = 1 */", false, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("EXPLAIN ANALYZE DELETE FROM users WHERE id = 1", false, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("PRAGMA writable_schema = ON", false, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("WITH x AS (SELECT 1) DELETE FROM users", true, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                SqlWorkbenchGuard.validate("UPDATE users SET a = 1 WHERE 2 = 2 OR id = 0", true, null, null, false));
    }
}
