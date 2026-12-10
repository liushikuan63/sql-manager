package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** EXP-16A A1/A3/A4/A5: bounded read-only count and primary-key digest against real H2 storage. */
class EtlTargetEvidenceAdapterTest {
    private static final String TABLE_ID = repeat('d', 64);
    private final ObjectMapper json = new ObjectMapper();
    private DataSourceMapper dataSources;
    private JdbcConnectionFactory connections;
    private String url;
    private Connection raw;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        url = "jdbc:h2:mem:evidence-adapter-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000";
        dataSource.setURL(url);
        raw = DriverManager.getConnection(url);
        try (java.sql.Statement statement = raw.createStatement()) {
            statement.execute("CREATE TABLE \"target_rows\" (\"id\" BIGINT PRIMARY KEY, \"amount\" INT)");
            statement.execute("INSERT INTO \"target_rows\" VALUES (1, 10), (2, 20)");
        }
        DataSource entity = new DataSource();
        entity.setId(2L);
        entity.setDeleted(0);
        dataSources = mock(DataSourceMapper.class);
        when(dataSources.selectById(2L)).thenReturn(entity);
        connections = mock(JdbcConnectionFactory.class);
        when(connections.getConnection(any())).thenReturn(connection());
    }

    @Test
    void countsAndDigestsTheOrderedPrimaryKeys() {
        EtlTargetEvidenceAdapter adapter = adapter((connection, mysql, namespace, table) ->
                new EtlJdbcCompiler.ServerIdentity("server", TABLE_ID));
        EtlTargetEvidenceAdapter.Observation observation = adapter.observe(sink(), 10);
        assertEquals(2L, observation.count);
        assertEquals("OBSERVED", observation.verdict());
        assertNotNull(observation.pkDigest);
        assertTrue(observation.pkDigest.matches("[0-9a-f]{64}"));
        assertTrue(observation.json().contains("\"count\":2"));
        assertEquals(2L, count("target_rows"), "evidence collection must not write to the target");
    }

    @Test
    void aRowCountAboveTheBoundIsInsufficientInsteadOfTruncated() {
        EtlTargetEvidenceAdapter adapter = adapter((connection, mysql, namespace, table) ->
                new EtlJdbcCompiler.ServerIdentity("server", TABLE_ID));
        EtlTargetEvidenceAdapter.Observation observation = adapter.observe(sink(), 1);
        assertEquals("INSUFFICIENT", observation.verdict());
        assertEquals(2L, observation.count);
    }

    @Test
    void aDifferentLiveTableIdentityIsRejectedBeforeReadingRows() {
        EtlTargetEvidenceAdapter adapter = adapter((connection, mysql, namespace, table) ->
                new EtlJdbcCompiler.ServerIdentity("server", repeat('e', 64)));
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> adapter.observe(sink(), 10));
    }

    @Test
    void anUnreachableTargetIsUnavailable() throws Exception {
        when(connections.getConnection(any())).thenThrow(new java.sql.SQLException("private target down"));
        EtlTargetEvidenceAdapter adapter = adapter((connection, mysql, namespace, table) ->
                new EtlJdbcCompiler.ServerIdentity("server", TABLE_ID));
        assertCode("ETL_EVIDENCE_UNAVAILABLE", 503, () -> adapter.observe(sink(), 10));
    }

    @Test
    void aCallerSuppliedTargetShapeIsRejectedBeforeAnyConnection() {
        EtlTargetEvidenceAdapter adapter = adapter((connection, mysql, namespace, table) ->
                new EtlJdbcCompiler.ServerIdentity("server", TABLE_ID));
        ObjectNode invalid = sink();
        invalid.put("table", "");
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> adapter.observe(invalid, 10));
        ObjectNode noKeys = sink();
        noKeys.putArray("primaryKeys");
        assertCode("ETL_EVIDENCE_INVALID", 422, () -> adapter.observe(noKeys, 10));
        assertFalse(invalid.path("tableIdentity").asText().isEmpty());
    }

    private EtlTargetEvidenceAdapter adapter(EtlTargetEvidenceAdapter.Identity identity) {
        return new EtlTargetEvidenceAdapter(dataSources, connections,
                Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC), identity);
    }

    private ObjectNode sink() {
        ObjectNode sink = json.createObjectNode();
        sink.put("connectionId", 2L).put("dialect", "POSTGRESQL").put("catalog", "TARGET")
                .put("schema", "PUBLIC").put("table", "target_rows").put("tableIdentity", TABLE_ID);
        sink.putArray("primaryKeys").add("id");
        return sink;
    }

    private long count(String table) {
        try (java.sql.Statement statement = raw.createStatement();
             java.sql.ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM \"" + table + "\"")) {
            rows.next();
            return rows.getLong(1);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Advertises PostgreSQL 16 and read-only/autocommit without changing the real H2 storage. */
    private Connection connection() throws Exception {
        DatabaseMetaData metadata = raw.getMetaData();
        DatabaseMetaData advertised = (DatabaseMetaData) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{DatabaseMetaData.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getDatabaseProductName")) return "PostgreSQL";
                    if (method.getName().equals("getDatabaseMajorVersion")) return 16;
                    return invoke(metadata, method, args);
                });
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getMetaData": return advertised;
                        case "isReadOnly": return true;
                        case "getAutoCommit": return true;
                        case "setReadOnly": case "setAutoCommit": case "setNetworkTimeout": return null;
                        case "close": return null;
                        default: return invoke(raw, method, args);
                    }
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static void assertCode(String code, int status, org.junit.jupiter.api.function.Executable action) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, action);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
    }

    private static String repeat(char value, int count) {
        StringBuilder text = new StringBuilder(count);
        for (int index = 0; index < count; index++) text.append(value);
        return text.toString();
    }
}
