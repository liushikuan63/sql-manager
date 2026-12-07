package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.FailureCode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PhysicalConnectionVerifierTest {
    @Test void verifiesMysqlServerUuidAndFrozenTableBeforeDml() throws Exception {
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.source;
        Probe probe = new Probe(true);
        PhysicalConnectionVerifier.verify(probe.connection(), frozen);
        assertEquals("SELECT @@server_uuid, @@lower_case_table_names", probe.query);
        assertEquals(10, probe.queryTimeout);
        assertEquals(10000, probe.networkTimeout);
        assertEquals(0, probe.dml);
    }

    @Test void mysqlCaseInsensitiveIdentityFoldsCatalogAndTableWithRootLocale() throws Exception {
        ObjectNode frame = start();
        ObjectNode frozen = (ObjectNode) frame.at("/snapshot/plan/source");
        frozen.put("tableIdentity", WorkerJson.hash("jdbc-target-v1\u0000" + frozen.get("serverIdentity").textValue()
                + "\u0000sourcedb\u0000input_rows"));
        Probe probe = new Probe(true); probe.casing = 1;
        PhysicalConnectionVerifier.verify(probe.connection(), WorkerStart.parse(rehash(frame)).plan.source);
    }

    @Test void verifiesPostgresqlSystemIdentifierAndExactCatalog() throws Exception {
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.sink;
        Probe probe = new Probe(false);
        PhysicalConnectionVerifier.verify(probe.connection(), frozen);
        assertEquals("SELECT system_identifier::text FROM pg_control_system()", probe.query);
        probe.catalog = "different_database";
        assertEquals(FailureCode.SCHEMA_DRIFT, assertThrows(PhysicalConnectionVerifier.PreflightFailure.class,
                () -> PhysicalConnectionVerifier.verify(probe.connection(), frozen)).code);
    }

    @Test void anotherPhysicalServerIsNotAcceptedEvenAtTheSameUrl() throws Exception {
        Probe probe = new Probe(true); probe.physicalId = "other-server";
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.source;
        assertEquals(FailureCode.SCHEMA_DRIFT, assertThrows(PhysicalConnectionVerifier.PreflightFailure.class,
                () -> PhysicalConnectionVerifier.verify(probe.connection(), frozen)).code);
        assertEquals(0, probe.dml);
    }

    @Test void unavailableIdentityDoesNotFallBackToHostOrUrl() throws Exception {
        Probe probe = new Probe(false); probe.identityFailure = true;
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.sink;
        assertThrows(SQLException.class, () -> PhysicalConnectionVerifier.verify(probe.connection(), frozen));
        assertEquals(0, probe.urlReads);
    }

    @Test void nullCasingExtraRowsOrEmptyIdentifierFailClosed() throws Exception {
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.source;
        Probe missing = new Probe(true); missing.nullCasing = true;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(missing.connection(), frozen));
        Probe extra = new Probe(true); extra.rowCount = 2;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(extra.connection(), frozen));
        Probe empty = new Probe(true); empty.physicalId = "";
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(empty.connection(), frozen));
        Probe none = new Probe(true); none.rowCount = 0;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(none.connection(), frozen));
    }

    @Test void productMajorDriverNameAndDriverVersionMustMatch() throws Exception {
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.source;
        Probe major = new Probe(true); major.major = 9;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(major.connection(), frozen));
        Probe driver = new Probe(true); driver.driverVersion = "9.0.0";
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(driver.connection(), frozen));
        Probe name = new Probe(true); name.driverName = "Different driver";
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(name.connection(), frozen));
        Probe product = new Probe(true); product.product = "MariaDB";
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(product.connection(), frozen));
    }

    @Test void nonFreshConnectionsAndUnboundedNetworkTimeoutAreRejected() throws Exception {
        SnapshotPlan.FrozenTable frozen = WorkerStart.parse(start()).plan.source;
        Probe transaction = new Probe(true); transaction.autoCommit = false;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(transaction.connection(), frozen));
        Probe timeout = new Probe(true); timeout.ignoreTimeout = true;
        assertThrows(PhysicalConnectionVerifier.PreflightFailure.class, () -> PhysicalConnectionVerifier.verify(timeout.connection(), frozen));
    }

    private static final class Probe {
        String physicalId, product, driverName, driverVersion, catalog, query;
        int major, casing, rowCount = 1, networkTimeout, queryTimeout, urlReads, dml;
        boolean nullCasing, identityFailure, autoCommit = true, ignoreTimeout;
        Probe(boolean mysql) {
            physicalId = mysql ? MYSQL_ID : PG_ID;
            product = mysql ? "MySQL" : "PostgreSQL"; major = mysql ? 8 : 16;
            driverName = mysql ? "MySQL Connector/J" : "PostgreSQL JDBC Driver";
            driverVersion = mysql ? "8.0.33" : "42.7.1";
            catalog = mysql ? "SourceDb" : "warehouse";
        }
        Connection connection() {
            DatabaseMetaData metadata = proxy(DatabaseMetaData.class, (p, m, a) -> switch (m.getName()) {
                case "getDatabaseProductName" -> product;
                case "getDatabaseMajorVersion" -> major;
                case "getDriverName" -> driverName;
                case "getDriverVersion" -> driverVersion;
                case "supportsTransactions" -> true;
                case "getURL" -> { urlReads++; yield "jdbc:mysql://same-host/SourceDb"; }
                default -> defaultValue(m.getReturnType());
            });
            return proxy(Connection.class, (p, m, a) -> switch (m.getName()) {
                case "getAutoCommit" -> autoCommit;
                case "setAutoCommit" -> { autoCommit = (Boolean) a[0]; yield null; }
                case "getNetworkTimeout" -> networkTimeout;
                case "setNetworkTimeout" -> { if (!ignoreTimeout) networkTimeout = (Integer) a[1]; yield null; }
                case "getCatalog" -> catalog;
                case "getMetaData" -> metadata;
                case "createStatement" -> statement();
                case "prepareStatement", "commit" -> { dml++; throw new SQLException("UNEXPECTED_DML"); }
                default -> defaultValue(m.getReturnType());
            });
        }
        Statement statement() {
            return proxy(Statement.class, (p, m, a) -> switch (m.getName()) {
                case "setQueryTimeout" -> { queryTimeout = (Integer) a[0]; yield null; }
                case "executeQuery" -> {
                    query = (String) a[0];
                    if (identityFailure) throw new SQLException("private server error");
                    int[] position = {0};
                    yield proxy(ResultSet.class, (rp, rm, ra) -> switch (rm.getName()) {
                        case "next" -> ++position[0] <= rowCount;
                        case "getString" -> physicalId;
                        case "getInt" -> casing;
                        case "wasNull" -> nullCasing;
                        default -> defaultValue(rm.getReturnType());
                    });
                }
                default -> defaultValue(m.getReturnType());
            });
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(PhysicalConnectionVerifierTest.class.getClassLoader(), new Class<?>[]{type}, handler);
    }
    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }
}
