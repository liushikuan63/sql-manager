package com.sqlmanager.config;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Explicit compatibility ledger. Legacy adoption is an upgrade, never CREATE IF NOT EXISTS success. */
public class ManagementSchemaManager {
    static final int CURRENT_VERSION = 7;
    /** Runtime schema capability is independent from the database schema marker. */
    static final int CURRENT_RUNTIME_VERSION = 7;
    /** This binary may read schema-8 datasource credential versions in read-only compatibility mode. */
    static final boolean SUPPORTS_SCHEMA_8_COMPAT = true;
    public static final int MAX_COMPATIBLE_SCHEMA_VERSION = 13;
    static final int PREVIOUS_VERSION = 6;
    private static final String VERSION_TABLE = "t_management_schema_version";
    private static final String MEMBER_TABLE = "t_project_member";
    private static final String MEMBER_REQUEST_TABLE = "t_project_member_request";
    private static final Map<String, String[]> REQUIRED = new LinkedHashMap<>();
    private static final Map<String, String[]> ETL_REQUIRED = new LinkedHashMap<>();
    private static final Map<String, String[]> V7_REQUIRED = new LinkedHashMap<>();
    static {
        required("t_data_source", "id,name,db_type,host,port,db_name,username,password,charset,create_by,create_time,update_time,deleted");
        required("t_migration_project", "id,name,src_source_id,dest_source_id,src_schema,dest_schema,status,conflict_strategy,create_table_strategy,description,create_by,create_time,update_time,deleted");
        required("t_migration_task", "id,project_id,src_schema,src_table,dest_schema,dest_table,migrate_mode,where_condition,time_field,time_start,time_end,ignore_dup,batch_size,batch_interval_ms,status,total_rows,migrated_rows,last_pk_value,checkpoint_time,execution_generation,last_error,failure_code,failure_args,start_time,end_time,create_time,update_time,deleted");
        required("t_migration_shard_ckpt", "task_id,shard_no,lo_key,hi_key,last_pk_value,migrated_rows,status,update_time");
        required("t_type_mapping", "id,src_db_type,dest_db_type,src_type,dest_type,priority,is_system,create_time,update_time");
        required("t_validation_report", "id,task_id,check_type,src_count,dest_count,diff_count,diff_detail,result,duration_ms,create_time");
        required("t_operation_log", "id,user_id,action,target,detail,ip_address,create_time");
        required("t_migration_config", "id,config_key,config_value,config_label,options,description,create_time,update_time");
        required("t_sys_user", "id,username,password,real_name,role,status,create_time,update_time,deleted");
        etlRequired("t_etl_flow", "id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time");
        etlRequired("t_etl_flow_version", "id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,snapshot_hash,create_by,create_time");
        etlRequired("t_etl_run", "id,flow_id,version_id,version_no,protocol_version,snapshot_hash,status,execution_generation,create_by,create_time,update_time,start_time,end_time");
        etlRequired("t_etl_step_run", "id,run_id,node_id,node_kind,status,execution_generation,create_time,update_time");
        etlRequired("t_etl_request", "id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time");
        etlRequired("t_etl_target_lock", "id,target_key,run_id,execution_generation,create_time");
        etlRequired("t_etl_run_result", "id,execution_generation,snapshot_hash,summary_json,create_time");
        etlRequired("t_etl_run_diagnostics", "id,execution_generation,snapshot_hash,diagnostics_json,create_time");
        etlRequired("t_etl_run_reject", "id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time");
        v7Required(MEMBER_TABLE, "id,project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted");
        v7Required(MEMBER_REQUEST_TABLE, "id,project_id,actor_id,idempotency_key,request_hash,member_id,result_revision,result_json,create_time");
    }

    enum Branch { FRESH, UPGRADE, CURRENT, COMPATIBLE }

    private final DataSource dataSource;
    private final RuntimeExecutionGate gate;
    private final boolean migrationEnabled;
    private final boolean schema8CredentialCompatibilityEnabled;
    private boolean preflightCompleted;
    private Integer preflightVersion;
    private Branch preflightBranch;

    public ManagementSchemaManager(DataSource dataSource, RuntimeExecutionGate gate, boolean migrationEnabled) {
        this(dataSource, gate, migrationEnabled, false);
    }

    public ManagementSchemaManager(DataSource dataSource, RuntimeExecutionGate gate, boolean migrationEnabled,
                                  boolean schema8CredentialCompatibilityEnabled) {
        this.dataSource = dataSource;
        this.gate = gate;
        this.migrationEnabled = migrationEnabled;
        this.schema8CredentialCompatibilityEnabled = schema8CredentialCompatibilityEnabled;
    }

    /** Read-only classification that must run before any business SQL script executes. */
    public synchronized void prepareSqlInitialization() {
        gate.assertOwnershipHeld();
        preflightCompleted = false;
        preflightBranch = null;
        try (Connection connection = dataSource.getConnection()) {
            Integer version = readVersion(connection);
            boolean anyBusinessTable = anyBusinessTable(connection);
            if (version != null && (version == 8 || version == 9 || version == 10 || version == 11 || version == 12 || version == 13)) {
                if (!SUPPORTS_SCHEMA_8_COMPAT || !schema8CredentialCompatibilityEnabled
                        || !isCompatibleRuntime(connection)) {
                    throw new SQLException("schema v8 requires schema8-compatible-read=true in a v7-compatible runtime");
                }
                validateV7CompatSchema8(connection);
                preflightBranch = Branch.COMPATIBLE;
            } else if (version != null && version == CURRENT_VERSION) {
                validateCurrent(connection);
                preflightBranch = Branch.CURRENT;
            } else if (version == null && !anyBusinessTable) {
                preflightBranch = Branch.FRESH;
            } else {
                // Every schema upgrade stays behind the explicit operator switch; the message now names
                // the version so a v6 deployment is not misled into thinking it is a legacy adoption.
                if (!migrationEnabled) {
                    throw new SQLException(version == null
                            ? "Unversioned management schema requires explicit APP_SCHEMA_MIGRATION_ENABLED=true"
                            : "Management schema upgrade from version " + version
                                    + " requires explicit APP_SCHEMA_MIGRATION_ENABLED=true");
                }
                if (version != null && version == PREVIOUS_VERSION) {
                    validateBase(connection);
                } else if (version != null && version == 5) {
                    validateLegacy(connection);
                    validateEtl(connection, false, false, false, true);
                } else if (version != null && (version == 4 || version == 3)) {
                    validateLegacy(connection);
                    validateEtl(connection, false, false, true, true);
                } else if (version != null && version == 2) {
                    validateLegacy(connection);
                    validateEtl(connection, false, true, true, true);
                } else if (version != null && version == 1) {
                    validateLegacy(connection);
                    validateEtl(connection, true, true, true, true);
                } else if (version == null) {
                    // Explicit legacy adoption (gated by APP_SCHEMA_MIGRATION_ENABLED) is the only path
                    // allowed to repair an unversioned management schema before it is validated.
                    DataInitializer.upgradeLegacySchema(connection);
                    validateLegacy(connection);
                    validateEtl(connection, true, true, true, true);
                } else {
                    throw new SQLException("unsupported legacy schema version");
                }
                if (version == null || version < PREVIOUS_VERSION) {
                    boolean allowPreV4TablesAbsent = version == null || version < 4;
                    validatePhases(connection, allowPreV4TablesAbsent);
                    validateCreation(connection, allowPreV4TablesAbsent);
                    validateRepair(connection, allowPreV4TablesAbsent);
                }
                // Runs after legacy adoption has repaired missing columns, still before any schema script.
                // The owner mapping is checked before any v7 DDL may execute.
                preflightOwnerPlan(connection);
                preflightBranch = Branch.UPGRADE;
            }
            preflightVersion = version;
            preflightCompleted = true;
        } catch (Exception failure) {
            gate.failClosed("MANAGEMENT_SCHEMA_PREFLIGHT_FAILED");
            throw new IllegalStateException("Management schema preflight failed. Unknown future versions are refused; "
                    + "legacy adoption requires APP_SCHEMA_MIGRATION_ENABLED=true. Preserve data and inspect the schema offline.", failure);
        }
    }

    synchronized Branch branch() {
        if (!preflightCompleted) throw new IllegalStateException("schema preflight must complete first");
        return preflightBranch;
    }

    /**
     * Completes the staged initialization after the schema scripts have run: backfill the initial
     * OWNER rows in one transaction, validate every v7 invariant (including the byte-exact role scan
     * that compensates for engines without enforced CHECK constraints), then advance the ledger.
     * Recording the version is always the last step; a failure leaves the previous marker intact.
     */
    public synchronized void validateAndRecord() {
        gate.assertOwnershipHeld();
        try (Connection connection = dataSource.getConnection()) {
            if (!preflightCompleted) {
                throw new SQLException("schema preflight must complete before validation/recording");
            }
            Integer version = readVersion(connection);
            if (version != null && (version >= 8 && version <= MAX_COMPATIBLE_SCHEMA_VERSION) && SUPPORTS_SCHEMA_8_COMPAT) {
                if (!schema8CredentialCompatibilityEnabled) {
                    throw new SQLException("schema8-compatible-read is disabled for this runtime");
                }
                validateV7CompatSchema8(connection);
                return;
            }
        if (version != null && version == CURRENT_VERSION) {
                validateCurrent(connection);
                return;
            }
            if (!Objects.equals(preflightVersion, version)) {
                throw new SQLException("schema ledger changed after preflight");
            }
            if (version == null) {
                // Unversioned legacy adoption has already repaired missing columns during preflight;
                // the initial OWNER rows still have to be backfilled before the marker may advance.
                validateBase(connection);
                preflightOwnerPlan(connection);
                backfillProjectMembers(connection);
                validateV7(connection);
                insertVersion(connection);
                validateCurrent(connection);
                preflightVersion = CURRENT_VERSION;
                return;
            }
            validateBase(connection);
            preflightOwnerPlan(connection);
            backfillProjectMembers(connection);
            validateV7(connection);
            if (!compareAndSetVersion(connection, version)) {
                // A concurrent instance may have completed the same migration. Accept only a fully
                // valid v7 ledger; anything else stays refused.
                Integer now = readVersion(connection);
                if (now == null || now != CURRENT_VERSION) {
                    throw new SQLException("schema version CAS refused");
                }
                validateCurrent(connection);
                return;
            }
            validateCurrent(connection);
            preflightVersion = CURRENT_VERSION;
        } catch (Exception failure) {
            gate.failClosed("MANAGEMENT_SCHEMA_VALIDATION_FAILED");
            throw new IllegalStateException("Management schema validation/version recording failed; startup refused. "
                    + "No version is advanced before compatibility validation.", failure);
        }
    }

    /** The staged initializer completes the migration through {@link #validateAndRecord()}. */
    public synchronized void finishStagedInitialization() {
        validateAndRecord();
    }

    /**
     * Current ledger version as last observed by the read-only preflight.
     * Used by the v8 step to pin its compare-and-set to the version it actually validated.
     */
    synchronized Integer preflightVersion() {
        if (!preflightCompleted) throw new IllegalStateException("schema preflight must complete first");
        return preflightVersion;
    }

    /** Reads the current durable ledger after a staged fresh-schema initialization. */
    synchronized Integer currentSchemaVersion() {
        try (Connection connection = dataSource.getConnection()) {
            return readVersion(connection);
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to read management schema version after initialization", failure);
        }
    }

    private boolean anyBusinessTable(Connection connection) throws SQLException {
        java.util.Set<String> tables = new java.util.LinkedHashSet<>(REQUIRED.keySet());
        tables.addAll(ETL_REQUIRED.keySet());
        tables.add("t_migration_task_phase");
        tables.add("t_migration_creation");
        tables.add("t_validation_repair");
        for (String table : tables) {
            if (tableExists(connection, table)) return true;
        }
        return false;
    }

    private boolean isCompatibleRuntime(Connection connection) throws SQLException {
        if (!schema8CredentialCompatibilityEnabled) {
            throw new SQLException("schema8-compatible-read is disabled for this runtime");
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT minimum_runtime_version FROM "
                + VERSION_TABLE + " WHERE scope='management' AND schema_version BETWEEN 8 AND " + MAX_COMPATIBLE_SCHEMA_VERSION);
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) return false;
            int minimum = rows.getInt(1);
            return !rows.wasNull() && minimum == CURRENT_RUNTIME_VERSION && !rows.next();
        }
    }

    private void validateV7CompatSchema8(Connection connection) throws SQLException {
        validateBase(connection);
        validateV7(connection);
        Map<String, Column> sourceColumns = columns(connection, "t_data_source");
        Column pointer = sourceColumns.get("current_credential_version_no");
        if (pointer == null || pointer.type != Types.BIGINT || pointer.nullable != DatabaseMetaData.columnNullable) {
            throw new SQLException("datasource credential pointer column mismatch");
        }
        String versionTable = "t_data_source_credential_version";
        if (!tableExists(connection, versionTable)) {
            throw new SQLException("required v8 datasource credential compatibility table missing");
        }
        Map<String, Column> versions = columns(connection, versionTable);
        for (String name : new String[]{"datasource_id", "version_no", "key_id", "cipher_text",
                "credential_digest", "digest_algorithm", "created_by", "created_at"}) {
            if (!versions.containsKey(name)) throw new SQLException("datasource credential version structure mismatch: " + name);
        }
        requireType(versions, "datasource_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(versions, "version_no", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(versions, "key_id", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 32);
        Column cipher = versions.get("cipher_text");
        if (cipher == null || cipher.nullable != DatabaseMetaData.columnNoNulls
                || (cipher.type != Types.CLOB && cipher.type != Types.LONGVARCHAR
                && cipher.type != Types.LONGNVARCHAR
                && !((cipher.type == Types.VARCHAR || cipher.type == Types.NVARCHAR) && cipher.size >= 4096))) {
            throw new SQLException("datasource credential cipher_text column mismatch");
        }
        requireType(versions, "credential_digest", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 64);
        requireType(versions, "digest_algorithm", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 32);
        requireType(versions, "created_by", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(versions, "created_at", Types.TIMESTAMP, DatabaseMetaData.columnNoNulls, 0);
        validatePrimaryKey(connection, versionTable);
        requireUnique(connection, versionTable, "datasource_id,version_no");
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT d.id FROM t_data_source d"
                     + " LEFT JOIN " + versionTable + " v"
                     + " ON v.datasource_id=d.id AND v.version_no=d.current_credential_version_no"
                     + " WHERE d.current_credential_version_no IS NOT NULL AND v.datasource_id IS NULL")) {
            if (rows.next()) throw new SQLException("datasource credential pointer is dangling");
        }
    }
    private static Integer readVersion(Connection connection) throws SQLException {
        if (!tableExists(connection, VERSION_TABLE)) return null;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT scope,schema_version,minimum_runtime_version,validated_at FROM " + VERSION_TABLE)) {
            if (!rows.next() || !"management".equals(rows.getString(1))) throw new SQLException("malformed schema ledger");
            int version = rows.getInt(2);
            if (rows.wasNull() || version < 0 || version > MAX_COMPATIBLE_SCHEMA_VERSION) {
                throw new SQLException("unsupported schema version");
            }
            int minimum = rows.getInt(3);
            if (rows.wasNull() || rows.getTimestamp(4) == null || rows.next()) {
                throw new SQLException("incompatible schema ledger");
            }
            if (version <= CURRENT_VERSION) {
                if (minimum != version) throw new SQLException("incompatible schema ledger");
            } else if ((version >= 8 && version <= MAX_COMPATIBLE_SCHEMA_VERSION) && SUPPORTS_SCHEMA_8_COMPAT) {
                if (minimum != 7) throw new SQLException("incompatible schema ledger");
            } else {
                throw new SQLException("unsupported schema version");
            }
            return version;
        }
    }

    private void insertVersion(Connection connection) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + VERSION_TABLE
                    + " (scope VARCHAR(64) PRIMARY KEY, schema_version INT NOT NULL, "
                    + "minimum_runtime_version INT NOT NULL, validated_at TIMESTAMP NOT NULL)");
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + VERSION_TABLE
                    + " (scope,schema_version,minimum_runtime_version,validated_at) VALUES ('management',?,?,CURRENT_TIMESTAMP)")) {
                insert.setInt(1, CURRENT_VERSION);
                insert.setInt(2, CURRENT_VERSION);
                if (insert.executeUpdate() != 1) throw new SQLException("schema version insert refused");
            }
            gate.assertOwnershipHeld();
            connection.commit();
        } catch (Exception failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            throw failure;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    /** @return false when the ledger row is no longer at {@code expected} (a concurrent writer may have won). */
    boolean compareAndSetVersion(Connection connection, int expected) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (PreparedStatement update = connection.prepareStatement("UPDATE " + VERSION_TABLE
                + " SET schema_version=?, minimum_runtime_version=?, validated_at=CURRENT_TIMESTAMP"
                + " WHERE scope='management' AND schema_version=? AND minimum_runtime_version=?")) {
            update.setInt(1, CURRENT_VERSION);
            update.setInt(2, CURRENT_VERSION);
            update.setInt(3, expected);
            update.setInt(4, expected);
            int changed = update.executeUpdate();
            gate.assertOwnershipHeld();
            if (changed != 1) {
                connection.rollback();
                return false;
            }
            connection.commit();
            return true;
        } catch (Exception failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            throw failure;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void validateCurrent(Connection connection) throws SQLException {
        validateBase(connection);
        validateV7(connection);
    }

    private void validateBase(Connection connection) throws SQLException {
        validateLegacy(connection);
        validateEtl(connection, false, false, false, false);
        validatePhases(connection, false);
        validateCreation(connection, false);
        validateRepair(connection, false);
    }

    private void preflightOwnerPlan(Connection connection) throws SQLException {
        if (!tableExists(connection, "t_migration_project") || !tableExists(connection, "t_sys_user")) {
            throw new SQLException("owner preflight prerequisites missing");
        }
        List<Long> invalidProjects = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT p.id FROM t_migration_project p LEFT JOIN t_sys_user u ON u.id=p.create_by "
                        + "AND u.deleted=0 AND u.status=1 WHERE p.create_by IS NULL "
                        + "OR p.create_time IS NULL OR p.update_time IS NULL OR u.id IS NULL ORDER BY p.id")) {
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) invalidProjects.add(rows.getLong(1));
            }
        }
        if (!invalidProjects.isEmpty()) {
            throw new SQLException("invalid project owner mapping: " + invalidProjects);
        }
        if (!tableExists(connection, MEMBER_TABLE)) return;
        validateMemberStructure(connection);
        List<Long> conflicts = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT m.project_id,m.user_id,m.role,m.revision,m.create_by,m.update_by,m.create_time,m.update_time,m.deleted,"
                             + "p.id,p.create_by,p.create_time,p.update_time "
                             + "FROM t_project_member m LEFT JOIN t_migration_project p ON p.id=m.project_id "
                             + "ORDER BY m.project_id,m.user_id")) {
            while (rows.next()) {
                long projectId = rows.getLong(1);
                long userId = rows.getLong(2);
                long ownerId = rows.getLong(11);
                boolean projectMissing = rows.getObject(10) == null;
                boolean exact = !projectMissing
                        && userId == ownerId
                        && canonicalRole(rows) && rows.getLong(4) == 1L
                        && rows.getLong(5) == ownerId && rows.getLong(6) == ownerId
                        && Objects.equals(rows.getTimestamp(7), rows.getTimestamp(12))
                        && Objects.equals(rows.getTimestamp(8), rows.getTimestamp(13))
                        && (rows.getInt(9) == 0 || rows.getInt(9) == 1);
                if (!exact) {
                    conflicts.add(projectId);
                    continue;
                }
                Long planned = countLong(connection, "SELECT COUNT(*) FROM t_project_member WHERE project_id=?", projectId);
                if (planned != null && planned > 1L) conflicts.add(projectId);
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM t_project_member m LEFT JOIN t_migration_project p ON p.id=m.project_id WHERE p.id IS NULL")) {
            rows.next();
            if (rows.getLong(1) != 0) throw new SQLException("orphan project member row");
        }
        if (!conflicts.isEmpty()) {
            throw new SQLException("project member migration conflict at projects: " + conflicts);
        }
    }

    private static boolean canonicalRole(ResultSet rows) throws SQLException {
        String role = rows.getString(3);
        if (role == null) return false;
        byte[] actual = role.getBytes(StandardCharsets.UTF_8);
        for (String allowed : new String[]{"OWNER", "EDITOR", "VIEWER"}) {
            if (java.util.Arrays.equals(actual, allowed.getBytes(StandardCharsets.UTF_8))) return true;
        }
        return false;
    }

    private void backfillProjectMembers(Connection connection) throws SQLException {
        gate.assertOwnershipHeld();
        if (!tableExists(connection, MEMBER_TABLE)) throw new SQLException("v7 member DDL did not execute");
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement projects = connection.prepareStatement(
                    "SELECT p.id,p.create_by,p.create_time,p.update_time FROM t_migration_project p ORDER BY p.id")) {
                try (ResultSet rows = projects.executeQuery()) {
                    while (rows.next()) {
                        long projectId = rows.getLong("id");
                        long ownerId = rows.getLong("create_by");
                        java.sql.Timestamp created = rows.getTimestamp("create_time");
                        java.sql.Timestamp updated = rows.getTimestamp("update_time");
                        try (PreparedStatement existing = connection.prepareStatement(
                                "SELECT role,revision,create_by,update_by,create_time,update_time,deleted"
                                        + " FROM t_project_member WHERE project_id=? AND user_id=?")) {
                            existing.setLong(1, projectId);
                            existing.setLong(2, ownerId);
                            try (ResultSet prior = existing.executeQuery()) {
                                if (prior.next()) {
                                    boolean exact = "OWNER".equals(prior.getString(1)) && prior.getLong(2) == 1L
                                            && prior.getLong(3) == ownerId && prior.getLong(4) == ownerId
                                            && Objects.equals(prior.getTimestamp(5), created)
                                            && Objects.equals(prior.getTimestamp(6), updated)
                                            && prior.getInt(7) == 0;
                                    if (!exact) throw new SQLException("existing owner row mismatch at project " + projectId);
                                    continue;
                                }
                            }
                        }
                        try (PreparedStatement insert = connection.prepareStatement(
                                "INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,create_time,update_time,deleted)"
                                        + " VALUES(?,?,'OWNER',1,?,?,?,?,0)")) {
                            insert.setLong(1, projectId);
                            insert.setLong(2, ownerId);
                            insert.setLong(3, ownerId);
                            insert.setLong(4, ownerId);
                            insert.setTimestamp(5, created);
                            insert.setTimestamp(6, updated);
                            if (insert.executeUpdate() != 1) throw new SQLException("project member insert refused");
                        }
                    }
                }
            }
            verifyMemberSet(connection);
            gate.assertOwnershipHeld();
            connection.commit();
        } catch (Exception failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            if (failure instanceof SQLException) throw (SQLException) failure;
            throw new SQLException("project member backfill failed", failure);
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void verifyMemberSet(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM t_project_member m LEFT JOIN t_migration_project p ON p.id=m.project_id WHERE p.id IS NULL")) {
            rows.next();
            if (rows.getLong(1) != 0) throw new SQLException("orphan project member row");
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT m.project_id,m.user_id,m.role,m.revision,m.create_by,m.update_by,m.create_time,m.update_time,"
                             + "m.deleted,p.create_by,p.create_time,p.update_time"
                             + " FROM t_project_member m JOIN t_migration_project p ON p.id=m.project_id")) {
            while (rows.next()) {
                long ownerId = rows.getLong(10);
                if (!"OWNER".equals(rows.getString(3)) || rows.getLong(2) != ownerId || rows.getLong(4) != 1L
                        || rows.getLong(5) != ownerId || rows.getLong(6) != ownerId
                        || !Objects.equals(rows.getTimestamp(7), rows.getTimestamp(11))
                        || !Objects.equals(rows.getTimestamp(8), rows.getTimestamp(12))
                        || (rows.getInt(9) != 0 && rows.getInt(9) != 1)) {
                    throw new SQLException("project member set mismatch at project " + rows.getLong(1));
                }
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM t_migration_project p LEFT JOIN t_project_member m"
                             + " ON m.project_id=p.id AND m.user_id=p.create_by WHERE m.project_id IS NULL")) {
            rows.next();
            if (rows.getLong(1) != 0) throw new SQLException("missing initial owner row");
        }
    }

    private void validateMemberStructure(Connection connection) throws SQLException {
        Map<String, Column> actual = columns(connection, MEMBER_TABLE);
        for (String name : V7_REQUIRED.get(MEMBER_TABLE)) {
            if (!actual.containsKey(name)) throw new SQLException("project member structure mismatch: " + name);
        }
        requireType(actual, "id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "project_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "user_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "role", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 16);
        requireType(actual, "revision", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "create_by", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "update_by", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "create_time", Types.TIMESTAMP, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "update_time", Types.TIMESTAMP, DatabaseMetaData.columnNoNulls, 0);
        Column deleted = actual.get("deleted");
        if (deleted == null || deleted.nullable != DatabaseMetaData.columnNoNulls
                || (deleted.type != Types.SMALLINT && deleted.type != Types.TINYINT)) {
            throw new SQLException("project member deleted column mismatch");
        }
        validatePrimaryKey(connection, MEMBER_TABLE);
        requireUnique(connection, MEMBER_TABLE, "project_id,user_id");
        requireIndex(connection, MEMBER_TABLE, "project_id,deleted");
        requireEnforcedChecks(connection);
    }

    private void validateMemberRequestStructure(Connection connection) throws SQLException {
        if (!tableExists(connection, MEMBER_REQUEST_TABLE)) {
            throw new SQLException("required v7 member request table missing");
        }
        Map<String, Column> actual = columns(connection, MEMBER_REQUEST_TABLE);
        for (String name : V7_REQUIRED.get(MEMBER_REQUEST_TABLE)) {
            if (!actual.containsKey(name)) throw new SQLException("project member request structure mismatch: " + name);
        }
        requireType(actual, "id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "project_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "actor_id", Types.BIGINT, DatabaseMetaData.columnNoNulls, 0);
        requireType(actual, "idempotency_key", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 64);
        requireType(actual, "request_hash", Types.VARCHAR, DatabaseMetaData.columnNoNulls, 64);
        requireType(actual, "member_id", Types.BIGINT, DatabaseMetaData.columnNullable, 0);
        requireType(actual, "result_revision", Types.BIGINT, DatabaseMetaData.columnNullable, 0);
        Column resultJson = actual.get("result_json");
        if (resultJson == null || resultJson.nullable != DatabaseMetaData.columnNullable
                || (resultJson.type != Types.CLOB && resultJson.type != Types.LONGVARCHAR
                && resultJson.type != Types.LONGNVARCHAR
                && !((resultJson.type == Types.VARCHAR || resultJson.type == Types.NVARCHAR)
                && resultJson.size >= 65535))) {
            throw new SQLException("project member request result_json mismatch");
        }
        requireType(actual, "create_time", Types.TIMESTAMP, DatabaseMetaData.columnNoNulls, 0);
        validatePrimaryKey(connection, MEMBER_REQUEST_TABLE);
        requireUnique(connection, MEMBER_REQUEST_TABLE, "project_id,actor_id,idempotency_key");
    }

    private static void requireType(Map<String, Column> columns, String name, int type, int nullable, int minSize)
            throws SQLException {
        Column column = columns.get(name);
        if (column == null || column.type != type || column.nullable != nullable || column.size < minSize) {
            throw new SQLException("project member column mismatch: " + name);
        }
    }

    /** The active-member query path must be covered by a real (project_id,deleted) index. */
    private static void requireIndex(Connection connection, String table, String expected) throws SQLException {
        java.util.Set<String> wanted = new LinkedHashSet<>(Arrays.asList(expected.split(",")));
        String schema = currentSchema(connection);
        for (String candidate : candidates(table)) {
            Map<String, java.util.Set<String>> indexes = new LinkedHashMap<>();
            try (ResultSet rows = connection.getMetaData().getIndexInfo(
                    connection.getCatalog(), schema, candidate, false, false)) {
                while (rows.next()) {
                    String index = rows.getString("INDEX_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    if (index == null || column == null) continue;
                    indexes.computeIfAbsent(index, ignored -> new LinkedHashSet<>())
                            .add(column.toLowerCase(Locale.ROOT));
                }
            }
            for (java.util.Set<String> columns : indexes.values()) {
                if (columns.equals(wanted)) return;
            }
        }
        throw new SQLException("required index missing: " + table + "(" + expected + ")");
    }

    /**
     * MySQL 5.7 has no enforced CHECK at all, so the byte-exact row scan in {@link #validateV7(Connection)}
     * is the compensating control there. PostgreSQL and H2 must declare the real named checks.
     */
    private static void requireEnforcedChecks(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null && product.toLowerCase(Locale.ROOT).startsWith("mysql")) return;
        java.util.Set<String> wanted = new LinkedHashSet<>(Arrays.asList(
                "ck_project_member_role", "ck_project_member_deleted", "ck_project_member_revision"));
        java.util.Set<String> found = new java.util.HashSet<>();
        for (String candidate : candidates(MEMBER_TABLE)) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS"
                            + " WHERE TABLE_NAME=? AND CONSTRAINT_TYPE='CHECK'")) {
                statement.setString(1, candidate);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) found.add(rows.getString(1).toLowerCase(Locale.ROOT));
                }
            }
            if (!found.isEmpty()) break;
        }
        for (String name : wanted) {
            if (!found.contains(name)) throw new SQLException("project member check constraint missing: " + name);
        }
    }

    private void validateV7(Connection connection) throws SQLException {
        if (!tableExists(connection, MEMBER_TABLE)) throw new SQLException("required v7 member table missing");
        validateMemberStructure(connection);
        validateMemberRequestStructure(connection);
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT project_id,user_id,role,revision,create_by,update_by,"
                     + "create_time,update_time,deleted FROM t_project_member")) {
            while (rows.next()) {
                long projectId = rows.getLong(1);
                long userId = rows.getLong(2);
                String role = rows.getString(3);
                long revision = rows.getLong(4);
                rows.getLong(5);
                boolean nullCreateBy = rows.wasNull();
                rows.getLong(6);
                boolean nullUpdateBy = rows.wasNull();
                java.sql.Timestamp created = rows.getTimestamp(7);
                java.sql.Timestamp updated = rows.getTimestamp(8);
                int deleted = rows.getInt(9);
                boolean nullDeleted = rows.wasNull();
                if (projectId <= 0L || userId <= 0L
                        || !("OWNER".equals(role) || "EDITOR".equals(role) || "VIEWER".equals(role))
                        || revision < 1L || nullCreateBy || nullUpdateBy || created == null || updated == null
                        || nullDeleted || (deleted != 0 && deleted != 1)) {
                    throw new SQLException("invalid v7 member values at project " + projectId);
                }
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM t_project_member m"
                     + " LEFT JOIN t_migration_project p ON p.id=m.project_id WHERE p.id IS NULL")) {
            rows.next();
            if (rows.getLong(1) != 0) throw new SQLException("orphan project member row");
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM t_migration_project p"
                     + " LEFT JOIN t_project_member m ON m.project_id=p.id AND m.role='OWNER' AND m.deleted=0"
                     + " WHERE m.project_id IS NULL")) {
            rows.next();
            if (rows.getLong(1) != 0) throw new SQLException("project without an active owner");
        }
    }

    private static Long countLong(Connection connection, String sql, long parameter) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, parameter);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }

    private void validateRepair(Connection connection, boolean allowAbsent) throws SQLException {
        gate.assertOwnershipHeld();
        String table = "t_validation_repair";
        if (!tableExists(connection, table)) {
            if (allowAbsent) return;
            throw new SQLException("required validation repair table missing");
        }
        Map<String, Column> actual = columns(connection, table);
        for (String name : new String[]{"id", "report_id", "task_id", "execution_generation", "create_by", "status", "target_state", "manifest", "result_json", "create_time", "update_time"}) {
            Column column = actual.get(name);
            if (column == null || column.nullable != ("result_json".equals(name) ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls)) {
                throw new SQLException("validation repair column/nullability mismatch");
            }
            if (name.endsWith("_id") || "execution_generation".equals(name) || "create_by".equals(name)) {
                if (column.type != Types.BIGINT) throw new SQLException("validation repair identity type mismatch");
            } else if (name.endsWith("_time")) {
                if (column.type != Types.TIMESTAMP) throw new SQLException("validation repair timestamp type mismatch");
            } else if ("manifest".equals(name) || "result_json".equals(name)) {
                if (column.type != Types.CLOB && column.type != Types.LONGVARCHAR && column.type != Types.LONGNVARCHAR
                        && !((column.type == Types.VARCHAR || column.type == Types.NVARCHAR) && column.size >= 2097152)) {
                    throw new SQLException("validation repair manifest requires large text storage");
                }
            } else if ((column.type != Types.VARCHAR && column.type != Types.NVARCHAR) || column.size < ("id".equals(name) ? 64 : 32)) {
                throw new SQLException("validation repair text capacity mismatch");
            }
        }
        validatePrimaryKey(connection, table);
    }

    private void validateCreation(Connection connection, boolean allowAbsent) throws SQLException {
        gate.assertOwnershipHeld();
        String table = "t_migration_creation";
        if (!tableExists(connection, table)) {
            if (allowAbsent) return;
            throw new SQLException("required migration creation table missing");
        }
        Map<String, Column> actual = columns(connection, table);
        for (String name : new String[]{"user_id", "idempotency_key", "request_hash", "project_id", "create_time"}) {
            Column column = actual.get(name);
            if (column == null || column.nullable != ("project_id".equals(name)
                    ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls)) {
                throw new SQLException("migration creation column/nullability mismatch");
            }
            if (name.endsWith("_id")) {
                if (column.type != Types.BIGINT) throw new SQLException("migration creation identity type mismatch");
            } else if ("create_time".equals(name)) {
                if (column.type != Types.TIMESTAMP) throw new SQLException("migration creation timestamp type mismatch");
            } else if ((column.type != Types.VARCHAR && column.type != Types.NVARCHAR) || column.size < 64) {
                throw new SQLException("migration creation key capacity mismatch");
            }
        }
        validatePrimaryKey(connection, table);
    }

    private void validatePhases(Connection connection, boolean allowAbsent) throws SQLException {
        gate.assertOwnershipHeld();
        String table = "t_migration_task_phase";
        if (!tableExists(connection, table)) {
            if (allowAbsent) return;
            throw new SQLException("required task phase table missing");
        }
        Map<String, Column> actual = columns(connection, table);
        String[] names = {"task_id", "execution_generation", "phase_code", "status", "failure_code", "related_report_id", "update_time"};
        for (String name : names) {
            Column column = actual.get(name);
            boolean optional = "failure_code".equals(name) || "related_report_id".equals(name);
            if (column == null || column.nullable != (optional ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls)) {
                throw new SQLException("task phase column/nullability mismatch");
            }
            if (name.endsWith("_id") || "execution_generation".equals(name)) {
                if (column.type != Types.BIGINT) throw new SQLException("task phase identity type mismatch");
            } else if ("update_time".equals(name)) {
                if (column.type != Types.TIMESTAMP) throw new SQLException("task phase timestamp type mismatch");
            } else if ((column.type != Types.VARCHAR && column.type != Types.NVARCHAR)
                    || column.size < ("failure_code".equals(name) ? 80 : 32)) {
                throw new SQLException("task phase text capacity mismatch");
            }
        }
        validatePrimaryKey(connection, table);
    }

    private void validateLegacy(Connection connection) throws SQLException {
        for (Map.Entry<String, String[]> contract : REQUIRED.entrySet()) {
            gate.assertOwnershipHeld();
            if (!tableExists(connection, contract.getKey())) throw new SQLException("required management table missing");
            Map<String, Column> columns = columns(connection, contract.getKey());
            for (String expected : contract.getValue()) {
                if (!columns.containsKey(expected)) throw new SQLException("required management column missing");
            }
            if ("t_migration_task".equals(contract.getKey())) {
                Column generation = columns.get("execution_generation");
                if (generation.type != Types.BIGINT || generation.nullable != DatabaseMetaData.columnNoNulls) {
                    throw new SQLException("execution generation must be BIGINT NOT NULL");
                }
            }
            validatePrimaryKey(connection, contract.getKey());
        }
        if (!DataInitializer.hasUniqueTypeMappingRule(connection)) throw new SQLException("type mapping unique identity missing");
    }

    private void validateEtl(Connection connection, boolean allowAbsent, boolean allowAbsentResult,
                             boolean allowAbsentDiagnostics, boolean allowAbsentReject) throws SQLException {
        for (Map.Entry<String, String[]> contract : ETL_REQUIRED.entrySet()) {
            gate.assertOwnershipHeld();
            String table = contract.getKey();
            if (!tableExists(connection, table)) {
                if (allowAbsent || (allowAbsentResult && "t_etl_run_result".equals(table))
                        || (allowAbsentDiagnostics && "t_etl_run_diagnostics".equals(table))
                        || (allowAbsentReject && "t_etl_run_reject".equals(table))) continue;
                throw new SQLException("required ETL table missing");
            }
            Map<String, Column> columns = columns(connection, table);
            for (String name : contract.getValue()) {
                Column column = columns.get(name);
                if (column == null) throw new SQLException("required ETL column missing");
                boolean optionalTime = "t_etl_run".equals(table) && ("start_time".equals(name) || "end_time".equals(name));
                if ((!optionalTime && column.nullable != DatabaseMetaData.columnNoNulls)
                        || (optionalTime && column.nullable != DatabaseMetaData.columnNullable)) {
                    throw new SQLException("required ETL nullability constraint mismatch");
                }
                if ("revision".equals(name) || "version_no".equals(name) || "draft_revision".equals(name)
                        || "execution_generation".equals(name) || "actor_id".equals(name)
                        || "create_by".equals(name) || "update_by".equals(name)) {
                    if (column.type != Types.BIGINT) throw new SQLException("ETL generation/identity type mismatch");
                } else if ("protocol_version".equals(name)) {
                    if (column.type != Types.INTEGER) throw new SQLException("ETL protocol type mismatch");
                } else if (name.endsWith("_time")) {
                    if (column.type != Types.TIMESTAMP) throw new SQLException("ETL timestamp type mismatch");
                } else if (name.endsWith("_json")) {
                    if (column.type != Types.CLOB && column.type != Types.LONGVARCHAR && column.type != Types.LONGNVARCHAR
                            && !((column.type == Types.VARCHAR || column.type == Types.NVARCHAR) && column.size >= 2097152)) {
                        throw new SQLException("ETL JSON requires a large text column");
                    }
                } else {
                    int minimumSize = name.endsWith("_hash") || "target_key".equals(name) ? 64
                            : "id".equals(name) && ("t_etl_request".equals(table) || "t_etl_target_lock".equals(table)) ? 64
                            : "name".equals(name) ? 200 : "description".equals(name) ? 2000
                            : "operation".equals(name) ? 160 : "node_id".equals(name) ? 128
                            : "node_kind".equals(name) ? 64 : "status".equals(name) ? 32 : 36;
                    if ((column.type != Types.CHAR && column.type != Types.VARCHAR && column.type != Types.NVARCHAR)
                            || column.size < minimumSize) {
                        throw new SQLException("ETL string capacity mismatch");
                    }
                }
            }
            validatePrimaryKey(connection, table);
            if ("t_etl_flow_version".equals(table)) {
                requireUnique(connection, table, "flow_id,version_no");
                requireUnique(connection, table, "flow_id,draft_revision");
            } else if ("t_etl_step_run".equals(table)) {
                requireUnique(connection, table, "run_id,node_id");
            } else if ("t_etl_request".equals(table)) {
                requireUnique(connection, table, "actor_id,operation,idempotency_key_hash");
            } else if ("t_etl_target_lock".equals(table)) {
                requireUnique(connection, table, "target_key");
            }
        }
    }

    private static void requireUnique(Connection connection, String table, String expected) throws SQLException {
        Map<String, java.util.Set<String>> indexes = new LinkedHashMap<>();
        java.util.Set<String> filtered = new java.util.HashSet<>();
        for (String candidate : candidates(table)) {
            try (ResultSet rows = connection.getMetaData().getIndexInfo(connection.getCatalog(), currentSchema(connection), candidate, true, false)) {
                while (rows.next()) {
                    String index = rows.getString("INDEX_NAME");
                    if (index == null || rows.getBoolean("NON_UNIQUE")) continue;
                    String condition = rows.getString("FILTER_CONDITION");
                    String column = rows.getString("COLUMN_NAME");
                    if ((condition != null && !condition.trim().isEmpty()) || column == null) {
                        filtered.add(index);
                        continue;
                    }
                    indexes.computeIfAbsent(index, ignored -> new java.util.LinkedHashSet<>()).add(column.toLowerCase(Locale.ROOT));
                }
            }
            if (!indexes.isEmpty()) break;
        }
        java.util.Set<String> wanted = new java.util.HashSet<>(java.util.Arrays.asList(expected.split(",")));
        for (Map.Entry<String, java.util.Set<String>> index : indexes.entrySet()) {
            if (!filtered.contains(index.getKey()) && wanted.equals(index.getValue())) return;
        }
        throw new SQLException("required unique constraint missing: " + table);
    }

    private static void validatePrimaryKey(Connection connection, String table) throws SQLException {
        Map<Short, String> key = new java.util.TreeMap<>();
        for (String candidate : candidates(table)) {
            try (ResultSet rows = connection.getMetaData().getPrimaryKeys(connection.getCatalog(), currentSchema(connection), candidate)) {
                while (rows.next()) key.put(rows.getShort("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
            if (!key.isEmpty()) break;
        }
        String expected = "t_migration_task_phase".equals(table) ? "task_id,execution_generation,phase_code"
                : "t_migration_creation".equals(table) ? "user_id,idempotency_key"
                : "t_migration_shard_ckpt".equals(table) ? "task_id,shard_no"
                : "t_data_source_credential_version".equals(table) ? "datasource_id,version_no" : "id";
        if (!expected.equals(String.join(",", key.values()))) throw new SQLException("management primary key mismatch");
    }

    static boolean tableExists(Connection connection, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = currentSchema(connection);
        for (String candidate : candidates(table)) {
            try (ResultSet rows = metadata.getTables(catalog, schema, pattern(metadata, candidate), new String[]{"TABLE"})) {
                while (rows.next()) {
                    if (candidate.equalsIgnoreCase(rows.getString("TABLE_NAME"))) return true;
                }
            }
        }
        return false;
    }

    static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        return columns(connection, table).containsKey(column.toLowerCase(Locale.ROOT));
    }

    private static Map<String, Column> columns(Connection connection, String table) throws SQLException {
        Map<String, Column> result = new LinkedHashMap<>();
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = currentSchema(connection);
        for (String candidate : candidates(table)) {
            try (ResultSet rows = metadata.getColumns(catalog, schema, pattern(metadata, candidate), null)) {
                while (rows.next()) {
                    if (candidate.equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
                        result.put(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                                new Column(rows.getInt("DATA_TYPE"), rows.getInt("NULLABLE"), rows.getInt("COLUMN_SIZE")));
                    }
                }
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }

    static String currentSchema(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if ("MySQL".equalsIgnoreCase(product)) {
            if (connection.getCatalog() == null) throw new SQLException("management catalog required");
            return null;
        }
        String schema = connection.getSchema();
        if (schema == null || schema.isEmpty()) throw new SQLException("management schema required");
        return schema;
    }

    private static String pattern(DatabaseMetaData metadata, String identifier) throws SQLException {
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) throw new SQLException("metadata identifier escape unavailable");
        return identifier.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private static String[] candidates(String name) {
        return new String[]{name, name.toUpperCase(Locale.ROOT)};
    }

    private static void required(String table, String columns) {
        REQUIRED.put(table, columns.split(","));
    }

    private static void etlRequired(String table, String columns) {
        ETL_REQUIRED.put(table, columns.split(","));
    }

    private static void v7Required(String table, String columns) {
        V7_REQUIRED.put(table, columns.split(","));
    }

    private static final class Column {
        final int type;
        final int nullable;
        final int size;

        Column(int type, int nullable, int size) {
            this.type = type;
            this.nullable = nullable;
            this.size = size;
        }
    }
}
