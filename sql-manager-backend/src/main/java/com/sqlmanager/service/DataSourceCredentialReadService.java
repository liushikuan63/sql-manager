package com.sqlmanager.service;

import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.ManagementSchemaManager;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.DataSourceCredentialVersion;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Read-only S1 resolver for datasource credentials when schema v8 is installed but the application
 * is running the v7-compatible build. It reads only the immutable version row selected by the
 * persisted pointer; it never creates, changes or rotates a credential.
 */
@Service
public class DataSourceCredentialReadService {

    private final JdbcTemplate jdbc;
    private final DataSourcePasswordCipher cipher;

    public DataSourceCredentialReadService(JdbcTemplate jdbc, DataSourcePasswordCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    public boolean isVersioned(Long datasourceId) {
        if (datasourceId == null || datasourceId < 1L) throw new IllegalArgumentException("datasource identity required");
        Integer schemaVersion = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version"
                + " WHERE scope='management'", Integer.class);
        if (schemaVersion == null || schemaVersion < 8) return false;
        if (schemaVersion > ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION) throw new IllegalStateException("unsupported credential schema version");
        List<Long> pointers = jdbc.queryForList("SELECT current_credential_version_no FROM t_data_source"
                + " WHERE id=? AND deleted=0", Long.class, datasourceId);
        if (pointers.isEmpty()) throw new IllegalStateException("datasource is unavailable");
        return pointers.get(0) != null;
    }

    public void assertLegacySnapshotCredentialUnchanged(DataSource source) {
        if (source == null || source.getId() == null) throw new IllegalArgumentException("datasource identity required");
        Integer schemaVersion = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version"
                + " WHERE scope='management'", Integer.class);
        if (schemaVersion == null || schemaVersion < 8) return;
        if (schemaVersion > ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION) throw new IllegalStateException("unsupported credential schema version");
        List<Long> pointers = jdbc.queryForList("SELECT current_credential_version_no FROM t_data_source"
                + " WHERE id=? AND deleted=0", Long.class, source.getId());
        if (pointers.isEmpty()) throw new IllegalStateException("datasource is unavailable");
        Long version = pointers.get(0);
        if (version == null) return;
        if (version.longValue() != 1L) throw new IllegalStateException("legacy ETL snapshot cannot prove rotated credential version");
        Integer unchanged = jdbc.queryForObject("SELECT COUNT(*) FROM t_data_source_credential_version"
                + " WHERE datasource_id=? AND version_no=1 AND cipher_text=?", Integer.class,
                source.getId(), source.getPassword());
        if (unchanged == null || unchanged != 1) {
            throw new IllegalStateException("legacy ETL snapshot credential no longer matches version one");
        }
    }

    public String password(DataSource source) {
        if (source == null || source.getId() == null) {
            throw new IllegalArgumentException("datasource identity required");
        }
        Integer schemaVersion = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version"
                + " WHERE scope='management'", Integer.class);
        if (schemaVersion == null || schemaVersion < 8) throw new IllegalStateException("versioned credential pointer is unavailable");
        if (schemaVersion > ManagementSchemaManager.MAX_COMPATIBLE_SCHEMA_VERSION) throw new IllegalStateException("unsupported credential schema version");
        List<Long> pointers = jdbc.queryForList("SELECT current_credential_version_no FROM t_data_source"
                + " WHERE id=? AND deleted=0", Long.class, source.getId());
        if (pointers.isEmpty()) throw new IllegalStateException("datasource is unavailable");
        Long version = pointers.get(0);
        if (version == null) { assertPlaintextDeadline(source.getPassword()); return cipher.decrypt(source.getPassword()); }
        if (version.longValue() == 1L) {
            Integer exactLegacy = jdbc.queryForObject("SELECT COUNT(*) FROM t_data_source_credential_version"
                    + " WHERE datasource_id=? AND version_no=1 AND cipher_text=?", Integer.class,
                    source.getId(), source.getPassword());
            if (exactLegacy == null || exactLegacy != 1) throw new IllegalStateException("legacy source credential differs from version one");
            assertPlaintextDeadline(source.getPassword());
            return cipher.decrypt(source.getPassword());
        }
        List<DataSourceCredentialVersion> rows = jdbc.query("SELECT datasource_id,version_no,key_id,cipher_text,"
                        + "credential_digest,digest_algorithm,created_by,created_at FROM t_data_source_credential_version"
                        + " WHERE datasource_id=? AND version_no=?",
                (row, index) -> {
                    DataSourceCredentialVersion result = new DataSourceCredentialVersion();
                    result.setDataSourceId(row.getLong("datasource_id"));
                    result.setVersionNo(row.getLong("version_no"));
                    result.setKeyId(row.getString("key_id"));
                    result.setCipherText(row.getString("cipher_text"));
                    result.setCredentialDigest(row.getString("credential_digest"));
                    result.setDigestAlgorithm(row.getString("digest_algorithm"));
                    result.setCreatedBy(row.getLong("created_by"));
                    java.sql.Timestamp created = row.getTimestamp("created_at");
                    result.setCreatedAt(created == null ? null : created.toLocalDateTime());
                    return result;
                }, source.getId(), version);
        if (rows.size() != 1) throw new IllegalStateException("datasource credential version is missing or ambiguous");
        DataSourceCredentialVersion row = rows.get(0);
        if (!source.getId().equals(row.getDataSourceId()) || !version.equals(row.getVersionNo())
                || row.getKeyId() == null || !row.getKeyId().matches("[A-Za-z0-9_-]{1,32}")
                || row.getCipherText() == null || !row.getCipherText().startsWith("v2:" + row.getKeyId() + ":")
                || row.getCredentialDigest() == null || row.getCredentialDigest().trim().isEmpty()
                || row.getDigestAlgorithm() == null || row.getDigestAlgorithm().trim().isEmpty()) {
            throw new IllegalStateException("datasource credential version is malformed");
        }
        return cipher.decryptVersion(row.getCipherText(), source.getId(), version);
    }

    /**
     * Contract v8 plaintext deadline: after 90 days from migration activation a legacy plaintext
     * credential may no longer be used. v1/v2 ciphertext stays readable forever; only raw legacy
     * values are blocked, and only when a v8 migration state row exists.
     */
    public void assertPlaintextDeadline(String storedValue) {
        if (storedValue != null && (storedValue.startsWith("v1:") || storedValue.startsWith("v2:"))) return;
        List<java.sql.Timestamp> activated;
        try {
            activated = jdbc.queryForList(
                    "SELECT activated_at FROM t_security_migration_state WHERE id=1", java.sql.Timestamp.class);
        } catch (org.springframework.dao.DataAccessException noStateTable) {
            return; // pre-v8 fixture or schema: no activation clock exists yet
        }
        if (activated.isEmpty() || activated.get(0) == null) return;
        java.time.Instant deadline = activated.get(0).toInstant().plus(90, java.time.temporal.ChronoUnit.DAYS);
        if (java.time.Instant.now().isAfter(deadline)) {
            throw new IllegalStateException("legacy plaintext credential deadline exceeded; rotate the credential to a v2 version");
        }
    }
}
