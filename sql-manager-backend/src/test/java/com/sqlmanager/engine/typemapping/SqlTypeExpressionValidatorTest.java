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
        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(p,0)", "SQLSERVER", true));
        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(38,s)", "SQLSERVER", true));
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(s,p)", "SQLSERVER", true));
    }

    @Test
    void rejectsDdlFragmentsCommentsQuotesAndUnsupportedMaxUsage() {
        assertFalse(SqlTypeExpressionValidator.isValid("INT); DROP TABLE audit_log;--", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(64) /* injected */", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR('64')", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("NVARCHAR(MAX)", "POSTGRESQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(64,2)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("DATETIME(6,2)", "MYSQL", false));
    }

    @Test
    void rejectsDecimalDeclarationsThatExceedDestinationCapacity() {
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(65,30)", "SQLSERVER", false));
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(38,38)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("NUMERIC(100,50)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("NUMERIC(100,50)", "SQLSERVER", false));
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(10,11)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(10,11)", "SQLSERVER", false));

        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(65,30)", "MYSQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(38,38)", "SQLSERVER", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NUMERIC(100,50)", "POSTGRESQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(10,11)", "POSTGRESQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NUMERIC(3,5)", "POSTGRESQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NUMBER(4,5)", "ORACLE", false));

        assertTrue(SqlTypeExpressionValidator.isValid("CHAR(255)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("CHAR(256)", "MYSQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("VARCHAR(65535)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(65536)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("BIT(65)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("TIMESTAMP(7)", "MYSQL", false));
    }
}
