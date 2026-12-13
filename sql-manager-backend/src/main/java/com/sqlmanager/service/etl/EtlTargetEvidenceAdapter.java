package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * EXP-16A: read-only target observation. The target comes only from the frozen sink, the connection
 * is read-only with a fixed timeout, and the adapter never issues DML/DDL. Identity is recomputed
 * from the live server and compared with the frozen identity before any row is read.
 */
@Component
public class EtlTargetEvidenceAdapter {
    interface Identity {
        EtlJdbcCompiler.ServerIdentity resolve(Connection connection, boolean mysql, String namespace, String table)
                throws Exception;
    }

    private final DataSourceMapper dataSources;
    private final JdbcConnectionFactory connections;
    private final Clock clock;
    private final Identity identities;

    /** Two constructors exist (the second injects Clock/Identity for tests); name the injected one. */
    @org.springframework.beans.factory.annotation.Autowired
    public EtlTargetEvidenceAdapter(DataSourceMapper dataSources, JdbcConnectionFactory connections) {
        this(dataSources, connections, Clock.systemUTC(),
                (connection, mysql, namespace, table) -> EtlJdbcCompiler.serverIdentity(connection, mysql, namespace, table, true));
    }

    EtlTargetEvidenceAdapter(DataSourceMapper dataSources, JdbcConnectionFactory connections, Clock clock,
                             Identity identities) {
        this.dataSources = dataSources;
        this.connections = connections;
        this.clock = clock;
        this.identities = identities;
    }

    /** A bounded observation: count plus a SHA-256 over the ordered primary-key tuples. */
    public static final class Observation {
        public final long count;
        public final String pkDigest;
        public final boolean insufficient;
        public final String sampledAt;
        public final long elapsedMillis;

        Observation(long count, String pkDigest, boolean insufficient, String sampledAt, long elapsedMillis) {
            this.count = count;
            this.pkDigest = pkDigest;
            this.insufficient = insufficient;
            this.sampledAt = sampledAt;
            this.elapsedMillis = elapsedMillis;
        }

        public String verdict() { return insufficient ? "INSUFFICIENT" : "OBSERVED"; }

        public String json() {
            StringBuilder out = new StringBuilder(160);
            out.append("{\"count\":").append(count);
            if (pkDigest == null) out.append(",\"pkDigest\":null");
            else out.append(",\"pkDigest\":\"").append(pkDigest).append('"');
            out.append(",\"pkDigestAlgo\":\"SHA-256\"")
                    .append(",\"sampledAt\":\"").append(sampledAt).append('"')
                    .append(",\"elapsedMillis\":").append(elapsedMillis)
                    .append('}');
            return out.toString();
        }
    }

    public Observation observe(JsonNode sink, int maxRows) {
        if (sink == null || !sink.isObject()) throw error("ETL_EVIDENCE_INVALID", 422);
        String dialect = sink.path("dialect").asText();
        boolean mysql = "MYSQL".equals(dialect);
        if (!mysql && !"POSTGRESQL".equals(dialect)) throw error("ETL_EVIDENCE_INVALID", 422);
        long connectionId = sink.path("connectionId").asLong();
        String catalog = sink.path("catalog").asText();
        String schema = sink.path("schema").asText();
        String table = sink.path("table").asText();
        String expectedTable = sink.path("tableIdentity").asText();
        String namespace = mysql ? catalog : schema;
        List<String> keys = new ArrayList<>();
        for (JsonNode key : sink.withArray("primaryKeys")) keys.add(key.asText());
        if (connectionId < 1L || namespace.isEmpty() || table.isEmpty() || keys.isEmpty()
                || !expectedTable.matches("[0-9a-f]{64}") || maxRows < 1) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        DataSource source = dataSources.selectById(connectionId);
        if (source == null || Integer.valueOf(1).equals(source.getDeleted())) {
            throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
        }
        long started = System.nanoTime();
        String sampledAt = clock.instant().toString();
        try (Connection connection = connections.getConnection(source)) {
            connection.setNetworkTimeout(Runnable::run, 10_000);
            connection.setReadOnly(true);
            connection.setAutoCommit(true);
            if (!connection.isReadOnly() || !connection.getAutoCommit()) {
                throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
            }
            if (!(mysql ? "MySQL" : "PostgreSQL").equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    || connection.getMetaData().getDatabaseMajorVersion() != (mysql ? 8 : 16)) {
                throw error("ETL_EVIDENCE_INVALID", 422);
            }
            EtlJdbcCompiler.ServerIdentity identity = identities.resolve(connection, mysql, namespace, table);
            if (!expectedTable.equals(identity.tableIdentity)) throw error("ETL_EVIDENCE_INVALID", 422);
            long count = count(connection, dialect, namespace, table);
            if (count > maxRows) {
                return new Observation(count, null, true, sampledAt, elapsed(started));
            }
            String digest = digest(connection, dialect, namespace, table, keys, maxRows);
            if (digest == null) return new Observation(count, null, true, sampledAt, elapsed(started));
            return new Observation(count, digest, false, sampledAt, elapsed(started));
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (Exception failure) {
            throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
        }
    }

    private static long count(Connection connection, String dialect, String namespace, String table) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + EtlJdbcCompiler.quoted(dialect, namespace) + "."
                        + EtlJdbcCompiler.quoted(dialect, table))) {
            statement.setQueryTimeout(10);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
                return row.getLong(1);
            }
        }
    }

    private static String digest(Connection connection, String dialect, String namespace, String table,
                                 List<String> keys, int maxRows) throws Exception {
        StringBuilder columns = new StringBuilder();
        StringBuilder order = new StringBuilder();
        for (String key : keys) {
            if (columns.length() > 0) { columns.append(','); order.append(','); }
            columns.append(EtlJdbcCompiler.quoted(dialect, key));
            order.append(EtlJdbcCompiler.quoted(dialect, key));
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + columns + " FROM " + EtlJdbcCompiler.quoted(dialect, namespace) + "."
                        + EtlJdbcCompiler.quoted(dialect, table) + " ORDER BY " + order)) {
            statement.setQueryTimeout(10);
            statement.setMaxRows(maxRows + 1);
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            int read = 0;
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (++read > maxRows) return null;
                    for (int index = 1; index <= keys.size(); index++) {
                        sha.update(canonical(rows.getObject(index)).getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : sha.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
            return hex.toString();
        }
    }

    private static String canonical(Object value) {
        if (value == null) return "N;";
        if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            return "B" + bytes.length + ":" + Base64.getEncoder().encodeToString(bytes) + ";";
        }
        if (value instanceof BigDecimal) {
            return "D" + ((BigDecimal) value).toPlainString() + ";";
        }
        String text = value.toString();
        return value.getClass().getSimpleName() + text.length() + ":" + text + ";";
    }

    private static long elapsed(long started) { return Math.max(0L, (System.nanoTime() - started) / 1_000_000L); }

    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
}
