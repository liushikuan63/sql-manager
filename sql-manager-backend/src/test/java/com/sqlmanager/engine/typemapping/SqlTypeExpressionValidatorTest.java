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
        assertTrue(SqlTypeExpressionValidator.isValid("INT UNSIGNED", "MYSQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("CHARACTER VARYING(64)", "POSTGRESQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("BIT VARYING(32)", "HIGHGO", false));
        assertTrue(SqlTypeExpressionValidator.isValid(
                "TIMESTAMP(6) WITH LOCAL TIME ZONE", "ORACLE", false));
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
    void rejectsUnknownAndCrossDialectTargetTypes() {
        assertFalse(SqlTypeExpressionValidator.isValid("BOGUS(n)", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR2(n)", "MYSQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("NVARCHAR(n)", "POSTGRESQL", true));
        assertFalse(SqlTypeExpressionValidator.isValid("JSONB", "SQLSERVER", true));
        assertFalse(SqlTypeExpressionValidator.isValid("BYTEA", "ORACLE", true));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(n)", "DB2", true));
    }

    @Test
    void rejectsDialectSpecificQualifiersOutsideTheirTargetDialect() {
        assertFalse(SqlTypeExpressionValidator.isValid(
                "TIMESTAMP WITH TIME ZONE", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid(
                "TIMESTAMP WITH LOCAL TIME ZONE", "POSTGRESQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("BIT VARYING(32)", "SQLSERVER", false));
        assertFalse(SqlTypeExpressionValidator.isValid("VARCHAR(64 CHAR)", "POSTGRESQL", false));
    }

    @Test
    void rejectsColumnDefinitionClausesThatAreNotTypeDeclarations() {
        String[] fragments = {
                "INT NOT NULL",
                "INT NULL",
                "INT UNIQUE",
                "INT GENERATED ALWAYS AS IDENTITY",
                "INT IDENTITY",
                "INT AUTO_INCREMENT",
                "INT ON UPDATE",
                "INT SPARSE",
                "INT ROWGUIDCOL"
        };
        for (String fragment : fragments) {
            assertFalse(SqlTypeExpressionValidator.isValid(fragment, "SQLSERVER", true), fragment);
        }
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

    @Test
    void validatesSqlServerFloatAndFractionalSecondsPrecisionRanges() {
        assertTrue(SqlTypeExpressionValidator.isValid("FLOAT(1)", "SQLSERVER", false));
        assertTrue(SqlTypeExpressionValidator.isValid("FLOAT(53)", "SQLSERVER", false));
        assertFalse(SqlTypeExpressionValidator.isValid("FLOAT(0)", "SQLSERVER", false));
        assertFalse(SqlTypeExpressionValidator.isValid("FLOAT(54)", "SQLSERVER", false));

        String[] temporalTypes = {"TIME", "DATETIME2", "DATETIMEOFFSET"};
        for (String temporalType : temporalTypes) {
            assertTrue(SqlTypeExpressionValidator.isValid(temporalType + "(0)", "SQLSERVER", false),
                    temporalType + "(0) should be valid");
            assertTrue(SqlTypeExpressionValidator.isValid(temporalType + "(7)", "SQLSERVER", false),
                    temporalType + "(7) should be valid");
            assertFalse(SqlTypeExpressionValidator.isValid(temporalType + "(8)", "SQLSERVER", false),
                    temporalType + "(8) should be rejected");
        }
    }

    @Test
    void validatesPostgreSqlFamilyTemporalPrecisionIncludingZoneQualifiers() {
        String[] databases = {"POSTGRESQL", "HIGHGO"};
        String[] temporalDeclarations = {
                "TIME(%d)",
                "TIME(%d) WITH TIME ZONE",
                "TIME(%d) WITHOUT TIME ZONE",
                "TIMESTAMP(%d)",
                "TIMESTAMP(%d) WITH TIME ZONE",
                "TIMESTAMP(%d) WITHOUT TIME ZONE"
        };

        for (String database : databases) {
            for (String declaration : temporalDeclarations) {
                assertTrue(SqlTypeExpressionValidator.isValid(String.format(declaration, 0), database, false),
                        database + " should accept precision 0 for " + declaration);
                assertTrue(SqlTypeExpressionValidator.isValid(String.format(declaration, 6), database, false),
                        database + " should accept precision 6 for " + declaration);
                assertFalse(SqlTypeExpressionValidator.isValid(String.format(declaration, 7), database, false),
                        database + " should reject precision 7 for " + declaration);
            }
        }
    }

    @Test
    void validatesMySqlFloatBinaryPrecisionRange() {
        assertTrue(SqlTypeExpressionValidator.isValid("FLOAT(0)", "MYSQL", false));
        assertTrue(SqlTypeExpressionValidator.isValid("FLOAT(53)", "MYSQL", false));
        assertFalse(SqlTypeExpressionValidator.isValid("FLOAT(54)", "MYSQL", false));
    }

    @Test
    void damengDecimalRequiresScaleNotGreaterThanPrecision() {
        // 达梦 NUMBER/DECIMAL 要求 m>=n（与 Oracle 允许 s>p 相反）
        assertTrue(SqlTypeExpressionValidator.isValid("NUMBER(38,38)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("DECIMAL(20,0)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NUMBER", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NUMERIC(5,5)", "DAMENG", false));
        assertFalse(SqlTypeExpressionValidator.isValid("NUMBER(4,5)", "DAMENG", false));
        assertFalse(SqlTypeExpressionValidator.isValid("DECIMAL(10,11)", "DAMENG", false));
        assertFalse(SqlTypeExpressionValidator.isValid("NUMBER(39,0)", "DAMENG", false));
        // Oracle 目标仍保留 s>p 语义
        assertTrue(SqlTypeExpressionValidator.isValid("NUMBER(4,5)", "ORACLE", false));
    }

    @Test
    void damengAcceptsOracleCompatibleLengthSemanticsAndCoreTypes() {
        assertTrue(SqlTypeExpressionValidator.isValid("VARCHAR2(64)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("NVARCHAR2(64)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("VARCHAR(64 CHAR)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("VARCHAR(64 BYTE)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("TIMESTAMP(6) WITH TIME ZONE", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("TIMESTAMP WITH TIME ZONE", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("BLOB", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("CLOB", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("VARBINARY(16)", "DAMENG", false));
        assertTrue(SqlTypeExpressionValidator.isValid("BOOLEAN", "DAMENG", false));
        // 放错方言的声明仍被拒绝
        assertFalse(SqlTypeExpressionValidator.isValid("BYTEA", "DAMENG", false));
        assertFalse(SqlTypeExpressionValidator.isValid("JSONB", "DAMENG", false));
        assertFalse(SqlTypeExpressionValidator.isValid("NVARCHAR(MAX)", "DAMENG", false));
    }
}
