package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.service.ecosystem.EcosystemService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit MySQL 8 IT for the production replay writer, not a worker or receipt test. */
class EtlMysqlRejectIdentityIT extends EtlJdbcRejectRuntime {
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String source = "df28src" + suffix;
    private final String destination = "df28dst" + suffix;

    @Test void requiresZeroModeOnTheActualReplayConnection() throws Exception {
        configureManagement("MYSQL", "DF28_MYSQL_");
        try (Connection connection = target(); Statement sql = connection.createStatement()) {
            assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
            assertEquals(8, connection.getMetaData().getDatabaseMajorVersion());
            assertEquals("df28_it", connection.getCatalog());
            sql.execute("CREATE TABLE " + source + " (id BIGINT PRIMARY KEY, marker BIGINT NOT NULL) ENGINE=InnoDB");
            sql.execute("CREATE TABLE " + destination
                    + " (id BIGINT AUTO_INCREMENT PRIMARY KEY, marker BIGINT NOT NULL) ENGINE=InnoDB");
        }
        assertEmpty();
        EtlJdbcCompiler compiler = new EtlJdbcCompiler(sources, new ModeConnections(true), gate,
                new EtlFileStore(root.toString()), new EtlHttpPolicy(""));
        compiler.setCredentialResolver(credentials);
        JsonNode snapshot = compiler.compile(definition());
        assertEquals("jdbc-batch-v1", snapshot.path("capabilityVersion").textValue());
        assertMappedIdentity(snapshot, destination, "marker");

        Map<String, Object> corrected = new LinkedHashMap<>();
        corrected.put("id", 0L);
        corrected.put("marker", 300L);
        List<Map<String, Object>> rows = Collections.singletonList(Collections.unmodifiableMap(corrected));
        ModeConnections unsafe = new ModeConnections(false);
        EtlFlowException denied = assertThrows(EtlFlowException.class, () -> write(snapshot, rows, unsafe));
        assertEquals(1, unsafe.verified);
        assertEquals(409, denied.getStatus());
        assertEquals("ETL_CONNECTION_CHANGED", denied.getCode());
        assertEmpty();

        ModeConnections safe = new ModeConnections(true);
        int written = write(snapshot, rows, safe);
        assertEquals(1, safe.verified);
        assertEquals(1, written);
        // Re-open outside the write transaction: an uncommitted row, generated id or extra row must fail.
        try (Connection connection = target(); Statement sql = connection.createStatement();
             ResultSet result = sql.executeQuery("SELECT id, marker FROM " + destination)) {
            assertTrue(result.next());
            long id = result.getLong(1);
            assertFalse(result.wasNull());
            assertEquals(0L, id);
            assertEquals(300L, result.getLong(2));
            assertFalse(result.next());
            System.out.println("DF28_MYSQL_REJECT_EVIDENCE mysql=8 unsafe=" + denied.getStatus()
                    + " unsafeRows=0 safeRows=" + written + " id=" + id + " marker=300 table=" + destination);
        }
    }

    private void assertEmpty() throws Exception {
        try (Connection connection = target(); Statement sql = connection.createStatement();
             ResultSet result = sql.executeQuery("SELECT id FROM " + destination)) {
            assertFalse(result.next(), "Replay silently allocated an auto-increment value");
        }
    }

    private int write(JsonNode snapshot, List<Map<String, Object>> rows, ModeConnections sessions) {
        EcosystemService replay = new EcosystemService(root.toString());
        replay.setDataSourceMapper(sources);
        replay.setJdbcConnectionFactory(sessions);
        // Exercise the actual private writer with a compiler-produced snapshot; never seed a parent run or receipt.
        return ReflectionTestUtils.<Integer>invokeMethod(replay, "writePatchedRowsToSnapshotTarget", snapshot, rows);
    }

    /** Configure only these real JDBC sessions. Never change a server default or substitute a query result. */
    private final class ModeConnections extends JdbcConnectionFactory {
        private final boolean preserveZero;
        private int verified;

        ModeConnections(boolean preserveZero) {
            super(EtlMysqlRejectIdentityIT.this.credentials, EtlMysqlRejectIdentityIT.this.gate, null);
            this.preserveZero = preserveZero;
        }

        @Override public Connection getConnection(DataSource source) throws Exception {
            Connection connection = super.getConnection(source);
            try (Statement sql = connection.createStatement()) {
                sql.execute(preserveZero ? "SET SESSION sql_mode='STRICT_TRANS_TABLES,NO_AUTO_VALUE_ON_ZERO'"
                        : "SET SESSION sql_mode='STRICT_TRANS_TABLES'");
                try (ResultSet result = sql.executeQuery("SELECT @@SESSION.sql_mode")) {
                    assertTrue(result.next());
                    List<String> modes = Arrays.asList(result.getString(1).split(","));
                    assertTrue(modes.contains("STRICT_TRANS_TABLES"));
                    assertEquals(preserveZero, modes.contains("NO_AUTO_VALUE_ON_ZERO"));
                    assertFalse(result.next());
                }
                verified++;
                return connection;
            } catch (Exception | AssertionError failure) {
                connection.close();
                throw failure;
            }
        }
    }

    private ObjectNode definition() {
        ObjectNode graph = json.createObjectNode().put("protocolVersion", 1);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", dataSourceId).put("schema", "df28_it").put("table", source);
        ArrayNode fields = nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings");
        for (String field : new String[]{"id", "marker"}) {
            fields.addObject().put("source", field).put("target", field);
        }
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", dataSourceId).put("schema", "df28_it").put("table", destination).put("writeMode", "INSERT");
        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "a").put("source", "read").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "b").put("source", "map").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        return graph;
    }
}
