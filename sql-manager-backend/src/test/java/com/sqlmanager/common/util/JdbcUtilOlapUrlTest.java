package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DBX-03: ClickHouse and Trino connection descriptors reached L1 on real instances. */
class JdbcUtilOlapUrlTest {

    @Test
    void clickHouseUsesItsOwnDriverAndHttpScheme() {
        assertEquals("com.clickhouse.jdbc.ClickHouseDriver", JdbcUtil.getDriverClass("CLICKHOUSE"));
        String url = JdbcUtil.buildJdbcUrl("CLICKHOUSE", "h", 8123, "dbx");
        assertTrue(url.startsWith("jdbc:clickhouse://h:8123/dbx?"), url);
        assertTrue(url.contains("socket_timeout="), url);
        assertTrue(url.contains("connect_timeout="), url);
    }

    @Test
    void trinoKeepsTheCatalogSchemaPathInTheDatabaseName() {
        assertEquals("io.trino.jdbc.TrinoDriver", JdbcUtil.getDriverClass("TRINO"));
        assertEquals("jdbc:trino://h:8080/memory/default",
                JdbcUtil.buildJdbcUrl("TRINO", "h", 8080, "memory/default"));
    }

    @Test
    void starRocksStillUsesTheMysqlDriverOnTheFePort() {
        assertEquals("com.mysql.cj.jdbc.Driver", JdbcUtil.getDriverClass("STARROCKS"));
        assertTrue(JdbcUtil.buildJdbcUrl("STARROCKS", "h", 9030, "dbx")
                .startsWith("jdbc:mysql://h:9030/dbx?"));
    }

    /** DBX-04: HiveServer2 binary Thrift on 10000; verified against Apache Hive 4.0.0. */
    @Test
    void hiveUsesHiveServer2SchemeAndHiveDriver() {
        assertEquals("org.apache.hive.jdbc.HiveDriver", JdbcUtil.getDriverClass("HIVE"));
        assertEquals("jdbc:hive2://h:10000/default",
                JdbcUtil.buildJdbcUrl("HIVE", "h", 10000, "default"));
    }

    /** DBX-05: Cassandra CQL over the DataStax driver; verified against Cassandra 4.1.12. */
    @Test
    void cassandraUsesTheWrapperDriverAndRequiresTheLocalDataCenter() {
        assertEquals("com.ing.data.cassandra.jdbc.CassandraDriver", JdbcUtil.getDriverClass("CASSANDRA"));
        assertEquals("jdbc:cassandra://h:9042/dbx?localdatacenter=datacenter1",
                JdbcUtil.buildJdbcUrl("CASSANDRA", "h", 9042, "dbx"));
    }

    /**
     * DBX-05: TDengine REST endpoint; verified against TDengine 3.3.0.0.
     *
     * <p>The {@code timezone} query parameter must NOT be emitted: measured on
     * taos-jdbcdriver 3.4.0, the REST driver ignores it (URL query and connection property
     * both), so advertising it would falsely suggest that instants are normalised.</p>
     */
    @Test
    void tdengineUsesTheRestDriverWithoutAFakeTimezoneParameter() {
        assertEquals("com.taosdata.jdbc.rs.RestfulDriver", JdbcUtil.getDriverClass("TDENGINE"));
        String withDb = JdbcUtil.buildJdbcUrl("TDENGINE", "h", 6041, "dbx");
        assertEquals("jdbc:TAOS-RS://h:6041/dbx", withDb);
        assertEquals("jdbc:TAOS-RS://h:6041/", JdbcUtil.buildJdbcUrl("TDENGINE", "h", 6041, null));
        assertEquals("jdbc:TAOS-RS://h:6041/", JdbcUtil.buildJdbcUrl("TDENGINE", "h", 6041, "  "));
        assertTrue(!withDb.toLowerCase(java.util.Locale.ROOT).contains("timezone"),
                "the REST driver ignores timezone; emitting it would be misleading: " + withDb);
    }
}
