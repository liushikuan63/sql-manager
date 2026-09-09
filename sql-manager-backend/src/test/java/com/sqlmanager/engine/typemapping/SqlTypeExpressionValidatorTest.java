package com.sqlmanager.engine.typemapping;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlTypeExpressionValidatorTest {

    @Test
    void acceptsSupportedDialectTypeDeclarationsAndMappingTemplates() {
        SqlTypeExpressionValidator.ValidationResult decimal = SqlTypeExpressionValidator.validate(
                " decimal( p, s ) ", "POSTGRESQL", true);
        SqlTypeExpressionValidator.ValidationResult sqlServerMax = SqlTypeExpressionValidator.validate(
                "nvarchar(max)", "SQLSERVER", false);
        SqlTypeExpressionValidator.ValidationResult interval = SqlTypeExpressionValidator.validate(
                "INTERVAL DAY(2) TO SECOND(6)", "ORACLE", false);
        SqlTypeExpressionValidator.ValidationResult oracleLengthSemantic = SqlTypeExpressionValidator.validate(
                "VARCHAR2(4000 CHAR)", "ORACLE", false);

        assertTrue(decimal.isValid());
        assertEquals("DECIMAL(P,S)", decimal.getNormalized());
        assertTrue(sqlServerMax.isValid());
        assertEquals("NVARCHAR(MAX)", sqlServerMax.getNormalized());
        assertTrue(interval.isValid());
        assertTrue(oracleLengthSemantic.isValid());
    }

    @Test
    void rejectsDdlFragmentsCommentsQuotesAndUnsupportedMaxUsage() {
        assertFalse(SqlTypeExpressionValidator.isValid("INT); DROP TABLE audit_log;--", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(64) /* injected */", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR('64')", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("NVARCHAR(MAX)", "POSTGRESQL", false));
    }
}
