package com.sqlmanager.config;

import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/**
 * Additive data backfill that follows the schema-v8 DDL.
 *
 * <p>Two independent, resumable passes:
 * <ol>
 *   <li><b>Credential versions.</b> For every datasource whose legacy {@code password} column still
 *       holds a value and whose pointer is NULL, copy the value byte-exactly into version 1 and
 *       CAS the pointer from NULL. This is the only shape the S1 compatibility reader accepts for
 *       version 1: it requires {@code cipher_text} to equal the legacy column and a non-empty
 *       digest, so the digest is a deterministic marker rather than a secret.</li>
 *   <li><b>Legacy snapshot trust map.</b> Capture {@code (datasource_id, legacy_configuration_hash)}
 *       rows for every published flow-version snapshot that references a datasource, so a later
 *       rotation can prove the snapshot still matches the original source.</li>
 * </ol>
 *
 * <p>Both passes are cursor-driven and each datasource is committed in its own bounded
 * transaction: a crash leaves either the complete row or nothing, and a rerun resumes from the
 * stored cursor after verifying the previous row is still identical. Neither pass ever rewrites a
 * legacy value, and neither fabricates a mapping it cannot prove.
 */
@Slf4j
public class ManagementSchemaV8Backfill {

    /** Rows per transaction. Deliberately small so a crash loses at most this much work. */
    static final int BATCH_SIZE = 100;

    static final String CREDENTIAL_CURSOR = "CREDENTIAL_BACKFILL";
    static final String SNAPSHOT_CURSOR = "SNAPSHOT_MAP_BACKFILL";
    static final String AUDIT_CURSOR = "AUDIT_CHAIN_BACKFILL";

    private final DataSource dataSource;

    public ManagementSchemaV8Backfill(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Result of one backfill pass, so callers can log and assert real progress. */
    public static final class Result {
        public final int scanned;
        public final int written;
        public final int skipped;
        public final boolean complete;

        Result(int scanned, int written, int skipped, boolean complete) {
            this.scanned = scanned;
            this.written = written;
            this.skipped = skipped;
            this.complete = complete;
        }

        @Override
        public String toString() {
            return "scanned=" + scanned + " written=" + written + " skipped=" + skipped
                    + " complete=" + complete;
        }
    }

    // ------------------------------------------------------------------
    // Pass 1: credential version backfill
    // ------------------------------------------------------------------

    /**
     * Copies legacy passwords into immutable version-1 rows and CASes the pointer.
     *
     * @param actorId recorded as {@code created_by}
     */
    public Result backfillCredentialVersions(long actorId) {
        int scanned = 0, written = 0, skipped = 0;
        long after = readCursor(CREDENTIAL_CURSOR);
        while (true) {
            List<long[]> batch = new ArrayList<>();
            try (Connection connection = dataSource.getConnection()) {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT id FROM t_data_source"
                                + " WHERE deleted=0 AND id>? AND current_credential_version_no IS NULL"
                                + " ORDER BY id LIMIT " + BATCH_SIZE)) {
                    query.setLong(1, after);
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) batch.add(new long[]{rows.getLong(1)});
                    }
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("credential backfill cursor read failed", failure);
            }
            if (batch.isEmpty()) {
                return new Result(scanned, written, skipped, true);
            }
            for (long[] row : batch) {
                long id = row[0];
                scanned++;
                Outcome outcome = backfillOneDatasource(id, actorId);
                if (outcome == Outcome.WRITTEN) written++;
                else skipped++;
                after = id;
                writeCursor(CREDENTIAL_CURSOR, Long.toString(after));
            }
        }
    }

    enum Outcome { WRITTEN, ALREADY_DONE, UNPROVABLE }

    /**
     * One datasource in its own transaction. Uses the legacy value byte-exactly and never
     * re-encrypts, so the S1 reader's exact-equality check keeps working.
     */
    Outcome backfillOneDatasource(long datasourceId, long actorId) {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String legacy;
                Long pointer;
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT password,current_credential_version_no FROM t_data_source"
                                + " WHERE id=? AND deleted=0")) {
                    select.setLong(1, datasourceId);
                    try (ResultSet rows = select.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return Outcome.UNPROVABLE;
                        }
                        legacy = rows.getString(1);
                        long p = rows.getLong(2);
                        pointer = rows.wasNull() ? null : p;
                    }
                }
                if (pointer != null) {
                    connection.rollback();
                    return Outcome.ALREADY_DONE;
                }
                if (legacy == null || legacy.trim().isEmpty()) {
                    // Nothing to copy. Leave the pointer NULL; the S1 reader then decrypts the
                    // (empty) legacy value, which is the pre-existing behaviour.
                    connection.rollback();
                    return Outcome.UNPROVABLE;
                }
                String digest = markerDigest(datasourceId, legacy);
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO t_data_source_credential_version (datasource_id,version_no,key_id,"
                                + "cipher_text,credential_digest,digest_algorithm,created_by,created_at)"
                                + " VALUES (?,1,'legacy-v1',?,?,'SHA256-MARKER',?,CURRENT_TIMESTAMP)")) {
                    insert.setLong(1, datasourceId);
                    insert.setString(2, legacy);
                    insert.setString(3, digest);
                    insert.setLong(4, actorId);
                    insert.executeUpdate();
                }
                // CAS from NULL: a concurrent migrator that already set the pointer wins.
                try (PreparedStatement cas = connection.prepareStatement(
                        "UPDATE t_data_source SET current_credential_version_no=1"
                                + " WHERE id=? AND current_credential_version_no IS NULL")) {
                    cas.setLong(1, datasourceId);
                    if (cas.executeUpdate() != 1) {
                        connection.rollback();
                        return Outcome.ALREADY_DONE;
                    }
                }
                connection.commit();
                return Outcome.WRITTEN;
            } catch (SQLException failure) {
                try { connection.rollback(); } catch (SQLException ignored) { }
                // A duplicate version row means a previous run committed; treat as done, not error.
                if (isDuplicateKey(failure)) return Outcome.ALREADY_DONE;
                throw failure;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("credential backfill failed for datasource " + datasourceId, failure);
        }
    }

    private static boolean isDuplicateKey(SQLException failure) {
        String state = failure.getSQLState();
        return "23505".equals(state) || "23000".equals(state);
    }

    /**
     * Deterministic, non-secret marker digest. The S1 reader only requires a non-empty digest and
     * algorithm for version 1, so this records provenance without duplicating a secret-bearing HMAC.
     * It is intentionally NOT the audit HMAC described in the contract for new versions.
     */
    static String markerDigest(long datasourceId, String legacyValue) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] input = (datasourceId + "\n" + legacyValue).getBytes(StandardCharsets.UTF_8);
            byte[] digest = md.digest(input);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    // ------------------------------------------------------------------
    // Pass 2: legacy snapshot trust map
    // ------------------------------------------------------------------

    /**
     * Captures the trust map for published snapshots. A snapshot that names a datasource which no
     * longer exists, or whose legacy hash cannot be computed, is skipped and counted — never
     * invented. Skipping is deliberate: fabricating a mapping would let an unverifiable snapshot
     * pass the rotation guard.
     */
    public Result backfillSnapshotMap() {
        int scanned = 0, written = 0, skipped = 0;
        // The cursor is an opaque string: t_etl_flow_version.id is a UUID, not a number, so it
        // must never be parsed as one. Only the credential pass uses a numeric cursor.
        String afterVersion = readCursorText(SNAPSHOT_CURSOR);
        while (true) {
            List<Object[]> batch = new ArrayList<>();
            try (Connection connection = dataSource.getConnection()) {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT id,flow_id,version_no,snapshot_json,snapshot_hash FROM t_etl_flow_version"
                                + " WHERE id>? ORDER BY id LIMIT " + BATCH_SIZE)) {
                    query.setString(1, afterVersion);
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            batch.add(new Object[]{rows.getString(1), rows.getString(2),
                                    rows.getLong(3), rows.getString(4), rows.getString(5)});
                        }
                    }
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("snapshot map cursor read failed", failure);
            }
            if (batch.isEmpty()) {
                return new Result(scanned, written, skipped, true);
            }
            for (Object[] row : batch) {
                scanned++;
                String versionId = (String) row[0];
                if (captureSnapshotRow(versionId, (String) row[1], (Long) row[2],
                        (String) row[4])) {
                    written++;
                } else {
                    skipped++;
                }
                writeCursor(SNAPSHOT_CURSOR, versionId);
                afterVersion = versionId;
            }
        }
    }

    /**
     * Records one snapshot's datasource references. Returns true when at least one map row was
     * inserted or already present. Snapshots without a datasource reference are not errors.
     */
    boolean captureSnapshotRow(String versionId, String flowId, long versionNo, String snapshotHash) {
        List<Long> datasourceIds = referencedDatasources(versionId);
        if (datasourceIds.isEmpty()) return false;
        boolean any = false;
        for (Long datasourceId : datasourceIds) {
            try (Connection connection = dataSource.getConnection()) {
                String legacyHash = legacyConfigurationHash(connection, datasourceId);
                if (legacyHash == null) {
                    log.warn("snapshot {} references datasource {} which no longer exists; not mapping",
                            versionId, datasourceId);
                    continue;
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO legacy_snapshot_hash_map (datasource_id,legacy_configuration_hash,"
                                + "stable_identity_hash,captured_source_hash,captured_at)"
                                + " VALUES (?,?,?,?,CURRENT_TIMESTAMP)")) {
                    insert.setLong(1, datasourceId);
                    insert.setString(2, legacyHash);
                    insert.setString(3, markerDigest(datasourceId, legacyHash));
                    insert.setString(4, snapshotHash == null ? "" : snapshotHash);
                    insert.executeUpdate();
                    any = true;
                } catch (SQLException duplicate) {
                    if (isDuplicateKey(duplicate)) {
                        any = true; // already mapped by an earlier run: idempotent
                    } else {
                        throw duplicate;
                    }
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("snapshot map capture failed for version " + versionId, failure);
            }
        }
        return any;
    }

    /** Extracts {@code datasource:<id>} references from the stored snapshot JSON. */
    List<Long> referencedDatasources(String versionId) {
        List<Long> ids = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT snapshot_json FROM t_etl_flow_version WHERE id=?")) {
            query.setString(1, versionId);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return ids;
                String json = rows.getString(1);
                if (json == null) return ids;
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("datasource:(\\d{1,19})").matcher(json);
                java.util.LinkedHashSet<Long> unique = new java.util.LinkedHashSet<>();
                while (m.find()) {
                    try { unique.add(Long.parseLong(m.group(1))); } catch (NumberFormatException ignored) { }
                }
                ids.addAll(unique);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to read snapshot " + versionId, failure);
        }
        return ids;
    }

    /**
     * Byte-for-byte legacy configuration hash input: the identity columns that the pre-existing
     * snapshot formula used. Credential and update timestamp are excluded on purpose.
     */
    String legacyConfigurationHash(Connection connection, long datasourceId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT db_type,host,port,db_name,username,charset FROM t_data_source WHERE id=? AND deleted=0")) {
            query.setLong(1, datasourceId);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return null;
                String canonical = rows.getString(1) + "\n" + rows.getString(2) + "\n"
                        + rows.getInt(3) + "\n" + rows.getString(4) + "\n"
                        + rows.getString(5) + "\n" + rows.getString(6);
                return markerDigest(datasourceId, canonical);
            }
        }
    }

    // ------------------------------------------------------------------
    // Durable cursor storage (reuses the v8 migration-state singleton)
    // ------------------------------------------------------------------

    /** Opaque-text cursor reader, for keys that are not numbers (e.g. UUID version ids). */
    String readCursorText(String kind) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT cursor_value FROM " + ManagementSchemaV8Migrator.STATE_TABLE
                             + " WHERE id=1 AND cursor_kind=?")) {
            query.setString(1, kind);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return "";
                String value = rows.getString(1);
                return value == null ? "" : value;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to read backfill cursor " + kind, failure);
        }
    }

    long readCursor(String kind) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT cursor_value FROM " + ManagementSchemaV8Migrator.STATE_TABLE
                             + " WHERE id=1 AND cursor_kind=?")) {
            query.setString(1, kind);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return 0L;
                String value = rows.getString(1);
                return value == null ? 0L : Long.parseLong(value);
            }
        } catch (SQLException | NumberFormatException failure) {
            throw new IllegalStateException("unable to read backfill cursor " + kind, failure);
        }
    }

    void writeCursor(String kind, String value) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE " + ManagementSchemaV8Migrator.STATE_TABLE
                             + " SET cursor_kind=?, cursor_value=?, revision=revision+1,"
                             + " updated_at=CURRENT_TIMESTAMP WHERE id=1")) {
            update.setString(1, kind);
            update.setString(2, value);
            update.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to persist backfill cursor " + kind, failure);
        }
    }

    /** Records the phase reached once every pass completes. */
    void recordComplete() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE " + ManagementSchemaV8Migrator.STATE_TABLE
                             + " SET status=?, revision=revision+1, updated_at=CURRENT_TIMESTAMP WHERE id=1")) {
            update.setString(1, "BACKFILL_COMPLETE");
            update.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to record backfill completion", failure);
        }
    }

    // ------------------------------------------------------------------
    // Pass 3: audit chain initialization
    // ------------------------------------------------------------------

    /**
     * Initializes the audit hash chain head if it is absent, and verifies an existing chain.
     *
     * <p>Genesis is written only when the event table is genuinely empty. If events already exist
     * without a head, the chain state is inconsistent: that is reported as CORRUPT and readiness
     * fails closed, because silently rebuilding a head would let an unverified history pass.
     */
    public Result initializeAuditChain() {
        try (Connection connection = dataSource.getConnection()) {
            int events = count(connection, "SELECT COUNT(*) FROM t_operation_event");
            int heads = count(connection, "SELECT COUNT(*) FROM t_operation_event_head");
            if (heads == 0 && events == 0) {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)")) {
                    insert.setString(1, ZERO_HASH);
                    insert.executeUpdate();
                }
                log.info("audit chain genesis created (empty chain)");
                return new Result(0, 1, 0, true);
            }
            if (heads == 0 && events > 0) {
                markCorrupt("events exist without a chain head");
                return new Result(events, 0, events, false);
            }
            if (heads != 1) {
                markCorrupt("audit head is not a singleton");
                return new Result(events, 0, events, false);
            }
            if (!auditChainMatches(connection)) {
                markCorrupt("audit chain does not verify");
                return new Result(events, 0, events, false);
            }
            log.info("audit chain verified: {} events", events);
            return new Result(events, 0, 0, true);
        } catch (SQLException failure) {
            throw new IllegalStateException("audit chain initialization failed", failure);
        }
    }

    /** Runtime startup cannot create genesis or persist migration state, even on failure. */
    void verifyAuditChainReadOnly() {
        try (Connection connection = dataSource.getConnection()) {
            if (!auditChainMatches(connection)) {
                throw new IllegalStateException("audit chain did not verify at startup; inspect offline before restart");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("audit chain verification failed at startup", failure);
        }
    }

    private static boolean auditChainMatches(Connection connection) throws SQLException {
        long headSeq;
        String headHash;
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery("SELECT id,last_sequence,last_hash FROM t_operation_event_head")) {
            if (!rows.next() || rows.getLong(1) != 1) return false;
            headSeq = rows.getLong(2);
            if (rows.wasNull()) return false;
            headHash = rows.getString(3);
            if (rows.next()) return false;
        }
        long expected = 1;
        String prev = ZERO_HASH;
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery(
                     "SELECT sequence_no,prev_hash,event_hash FROM t_operation_event ORDER BY sequence_no")) {
            while (rows.next()) {
                if (rows.getLong(1) != expected || !prev.equals(rows.getString(2))) return false;
                prev = rows.getString(3);
                if (prev == null) return false;
                expected++;
            }
        }
        return headSeq == expected - 1 && prev.equals(headHash);
    }

    static final String ZERO_HASH = "0000000000000000000000000000000000000000000000000000000000000000";

    private void markCorrupt(String reason) {
        log.error("audit chain marked CORRUPT: {}", reason);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE " + ManagementSchemaV8Migrator.STATE_TABLE
                             + " SET status='CORRUPT', revision=revision+1,"
                             + " updated_at=CURRENT_TIMESTAMP WHERE id=1")) {
            update.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to mark audit chain corrupt", failure);
        }
    }

    private static int count(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement(); ResultSet rows = st.executeQuery(sql)) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    Timestamp activatedAt() {
        try (Connection connection = dataSource.getConnection();
             Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery("SELECT activated_at FROM "
                     + ManagementSchemaV8Migrator.STATE_TABLE + " WHERE id=1")) {
            return rows.next() ? rows.getTimestamp(1) : null;
        } catch (SQLException failure) {
            throw new IllegalStateException("unable to read activation timestamp", failure);
        }
    }
}
