package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DBX-01/02 connection descriptor wiring for the newly declared products. */
class JdbcUtilProductUrlTest {

    @Test
    void postgresFamilyAliasesUseTheirDeclaredDriversAndSchemes() {
        assertEquals("com.kingbase8.Driver", JdbcUtil.getDriverClass("KINGBASE"));
        assertTrue(JdbcUtil.buildJdbcUrl("KINGBASE", "h", 54321, "db")
                .startsWith("jdbc:kingbase8://h:54321/db?"));
        assertEquals("org.postgresql.Driver", JdbcUtil.getDriverClass("OPENGAUSS"));
        assertTrue(JdbcUtil.buildJdbcUrl("OPENGAUSS", "h", 8000, "db")
                .startsWith("jdbc:postgresql://h:8000/db?"));
        assertEquals("org.postgresql.Driver", JdbcUtil.getDriverClass("POLARDB_PG"));
        assertTrue(JdbcUtil.buildJdbcUrl("POLARDB_PG", "h", 5432, "db")
                .startsWith("jdbc:postgresql://h:5432/db?"));
        assertEquals("org.postgresql.Driver", JdbcUtil.getDriverClass("ANTDB"));
        assertTrue(JdbcUtil.buildJdbcUrl("ANTDB", "h", 5432, "db")
                .startsWith("jdbc:postgresql://h:5432/db?"));
    }

    @Test
    void mysqlFamilyAliasesReuseMysqlCompatibleSchemes() {
        assertEquals("com.mysql.cj.jdbc.Driver", JdbcUtil.getDriverClass("TIDB"));
        assertTrue(JdbcUtil.buildJdbcUrl("TIDB", "h", 4000, "db").startsWith("jdbc:mysql://h:4000/db?"));
        assertEquals("com.oceanbase.jdbc.Driver", JdbcUtil.getDriverClass("OCEANBASE"));
        assertTrue(JdbcUtil.buildJdbcUrl("OCEANBASE", "h", 2881, "db")
                .startsWith("jdbc:oceanbase://h:2881/db?"));
        assertEquals("com.gbase.jdbc.Driver", JdbcUtil.getDriverClass("GBASE8A"));
        assertTrue(JdbcUtil.buildJdbcUrl("GBASE8A", "h", 5258, "db")
                .startsWith("jdbc:gbase://h:5258/db?"));
    }

    @Test
    void gbase8sAndOscarDescriptorsAreExplicit() {
        assertEquals("com.gbasedbt.jdbc.Driver", JdbcUtil.getDriverClass("GBASE8S"));
        assertEquals("jdbc:gbasedbt-sqli://h:9088/db", JdbcUtil.buildJdbcUrl("GBASE8S", "h", 9088, "db"));
        assertEquals("com.oscar.Driver", JdbcUtil.getDriverClass("OSCAR"));
        assertTrue(JdbcUtil.buildJdbcUrl("OSCAR", "h", 2003, "db")
                .startsWith("jdbc:oscar://h:2003/db?"));
    }

    @Test
    void unknownProductStillFailsClosed() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getDriverClass("NOT_A_DB"));
    }
}