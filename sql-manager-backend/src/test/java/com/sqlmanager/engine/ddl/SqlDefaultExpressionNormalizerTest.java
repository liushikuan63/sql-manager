package com.sqlmanager.engine.ddl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SqlDefaultExpressionNormalizerTest {

    @Test
    void normalizesKnownCrossDialectDefaults() {
        assertEquals("CURRENT_TIMESTAMP", SqlDefaultExpressionNormalizer.normalize("(SYSTIMESTAMP)", "MYSQL"));
        assertEquals("CURRENT_TIMESTAMP", SqlDefaultExpressionNormalizer.normalize("now()", "POSTGRESQL"));
        assertEquals("SYSDATETIME()", SqlDefaultExpressionNormalizer.normalize("CURRENT_TIMESTAMP(6)", "SQLSERVER"));
        assertEquals("TRUE", SqlDefaultExpressionNormalizer.normalize("true", "HIGHGO"));
        assertEquals("0", SqlDefaultExpressionNormalizer.normalize("false", "SQLSERVER"));
        assertEquals("'O''Brien'", SqlDefaultExpressionNormalizer.normalize("N'O''Brien'", "POSTGRESQL"));
    }

    @Test
    void rejectsExecutableOrTargetSpecificExpressions() {
        assertNull(SqlDefaultExpressionNormalizer.normalize("nextval('seq')", "POSTGRESQL"));
        assertNull(SqlDefaultExpressionNormalizer.normalize("0); DROP TABLE audit_log;--", "MYSQL"));
        assertNull(SqlDefaultExpressionNormalizer.normalize("GETDATE()", "POSTGRESQL"));
        assertNull(SqlDefaultExpressionNormalizer.normalize("0xDEADBEEF", "POSTGRESQL"));
    }
}
