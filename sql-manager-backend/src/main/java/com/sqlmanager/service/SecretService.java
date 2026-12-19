package com.sqlmanager.service;

import com.sqlmanager.common.security.SecretCipher;
import com.sqlmanager.common.security.SecretException;
import com.sqlmanager.service.audit.AuditUnavailableException;
import com.sqlmanager.service.audit.OperationEventService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable-version secret store (EXP-15B v8).
 *
 * <p>Every secret has one mutable head row ({@code t_secret}) and append-only version rows
 * ({@code t_secret_version}). Rotating a secret appends a new version and CASes the pointer; no
 * existing ciphertext is ever rewritten. Every write is one management transaction containing the
 * business rows, the idempotency record and the audit event. Lists and details never return
 * plaintext, ciphertext, key ids or digests.
 */
@Service
public class SecretService {

    public static final String GLOBAL = "GLOBAL";
    public static final String PROJECT = "PROJECT";
    public static final String ACTIVE = "ACTIVE";
    public static final String DISABLED = "DISABLED";
    public static final String DELETED = "DELETED";

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private static final Pattern SECRET_ID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ProjectAccessService access;
    private final OperationEventService audit;
    private final TransactionTemplate transaction;

    public SecretService(JdbcTemplate jdbc, SecretCipher cipher, ProjectAccessService access,
                         OperationEventService audit, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.access = access;
        this.audit = audit;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // ------------------------------------------------------------------ commands

    public Map<String, Object> create(String scopeType, Long scopeId, String name, String value,
                                      Long actorId, String globalRole, String idempotencyKey) {
        requireAdmin(globalRole);
        String normalized = normalizeName(name);
        long scope = resolveScope(scopeType, scopeId);
        requireValue(value);
        requireKey(idempotencyKey);
        String hash = sha256("CREATE|" + scopeType + "|" + scope + "|" + normalized + "|" + sha256(value));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "secret.create", idempotencyKey, hash);
                if (replay != null) return replay;
                String id = java.util.UUID.randomUUID().toString();
                long now = System.currentTimeMillis();
                if (jdbc.update("INSERT INTO t_secret (id,scope_type,scope_id,name,lifecycle_state,"
                                + "active_version_no,revision,deleted,created_by,created_at,updated_by,updated_at)"
                                + " VALUES (?,?,?,?,?,1,1,0,?,CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP)",
                        id, scopeType, scope, normalized, ACTIVE, actorId, actorId) != 1) {
                    throw new IllegalStateException("secret insert not confirmed");
                }
                appendVersion(id, 1L, scopeType, scope, value, actorId);
                Map<String, Object> reply = view(id, scopeType, scope, normalized, ACTIVE, 1L, 1L,
                        now, now, false);
                record(actorId, "secret.create", idempotencyKey, hash, reply);
                appendAudit(actorId, "SECRET_CREATE", id, normalized, scopeType, scope, 1L);
                return reply;
            });
        } catch (DuplicateKeyException concurrent) {
            Map<String, Object> replay = replay(actorId, "secret.create", idempotencyKey, hash);
            if (replay != null) return replay;
            throw SecretException.conflict("secret.nameConflict", "同一作用域内已存在同名密钥");
        } catch (AuditUnavailableException unavailable) {
            throw SecretException.unavailable("审计服务不可用，密钥未创建");
        }
    }

    public Map<String, Object> rotate(String secretId, String newValue, Long expectedRevision,
                                      Long actorId, String globalRole, String idempotencyKey) {
        requireAdmin(globalRole);
        requireSecretId(secretId);
        requireValue(newValue);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        String hash = sha256("ROTATE|" + secretId + "|" + expectedRevision + "|" + sha256(newValue));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "secret.rotate", idempotencyKey, hash);
                if (replay != null) return replay;
                SecretRow secret = lockSecret(secretId);
                if (!Objects.equals(secret.revision, expectedRevision)) throw revisionConflict();
                if (DELETED.equals(secret.lifecycleState)) throw SecretException.notFound();
                long nextVersion = nextVersion(secretId);
                appendVersion(secretId, nextVersion, secret.scopeType, secret.scopeId, newValue, actorId);
                long revision = expectedRevision + 1L;
                if (jdbc.update("UPDATE t_secret SET active_version_no=?,revision=?,updated_by=?,"
                                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=? AND deleted=0",
                        nextVersion, revision, actorId, secretId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = view(secretId, secret.scopeType, secret.scopeId, secret.name,
                        secret.lifecycleState, nextVersion, revision, secret.createdAt, System.currentTimeMillis(),
                        false);
                record(actorId, "secret.rotate", idempotencyKey, hash, reply);
                appendAudit(actorId, "SECRET_ROTATE", secretId, secret.name, secret.scopeType,
                        secret.scopeId, nextVersion);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw SecretException.unavailable("审计服务不可用，密钥未轮换");
        }
    }

    public Map<String, Object> changeLifecycle(String secretId, String targetState, Long expectedRevision,
                                               Long actorId, String globalRole, String idempotencyKey) {
        requireAdmin(globalRole);
        requireSecretId(secretId);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        if (!DISABLED.equals(targetState) && !ACTIVE.equals(targetState) && !DELETED.equals(targetState)) {
            throw SecretException.invalid("secret.invalidState", "密钥状态只能是 ACTIVE、DISABLED 或 DELETED");
        }
        String operation = "secret." + targetState.toLowerCase();
        String hash = sha256(operation + "|" + secretId + "|" + expectedRevision);
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, operation, idempotencyKey, hash);
                if (replay != null) return replay;
                SecretRow secret = lockSecret(secretId);
                if (!Objects.equals(secret.revision, expectedRevision)) throw revisionConflict();
                if (DELETED.equals(secret.lifecycleState) && !ACTIVE.equals(targetState)) {
                    throw SecretException.notFound();
                }                long revision = expectedRevision + 1L;
                int deleted = DELETED.equals(targetState) ? 1 : 0;
                if (jdbc.update("UPDATE t_secret SET lifecycle_state=?,revision=?,deleted=?,updated_by=?,"
                                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=?",
                        targetState, revision, deleted, actorId, secretId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = view(secretId, secret.scopeType, secret.scopeId, secret.name,
                        targetState, secret.activeVersionNo, revision, secret.createdAt,
                        System.currentTimeMillis(), false);
                record(actorId, operation, idempotencyKey, hash, reply);
                appendAudit(actorId, "SECRET_" + targetState, secretId, secret.name, secret.scopeType,
                        secret.scopeId, secret.activeVersionNo);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw SecretException.unavailable("审计服务不可用，密钥状态未变更");
        }
    }

    // ------------------------------------------------------------------ queries

    public List<Map<String, Object>> list(String scopeType, Long scopeId, Long actorId, String globalRole) {
        requireAdmin(globalRole);
        long scope = resolveScope(scopeType, scopeId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (SecretRow row : jdbc.query("SELECT id,scope_type,scope_id,name,lifecycle_state,"
                        + "active_version_no,revision,created_at,updated_at FROM t_secret"
                        + " WHERE scope_type=? AND scope_id=? AND deleted=0 ORDER BY name,id",
                (rows, index) -> mapRow(rows), scopeType, scope)) {
            result.add(view(row, false));
        }
        return result;
    }

    public Map<String, Object> detail(String secretId, Long actorId, String globalRole) {
        requireAdmin(globalRole);
        requireSecretId(secretId);
        return view(requireSecret(secretId), false);
    }

    public List<Map<String, Object>> versions(String secretId, Long actorId, String globalRole) {
        requireAdmin(globalRole);
        requireSecretId(secretId);
        SecretRow secret = requireSecret(secretId);
        List<Map<String, Object>> result = new ArrayList<>();
        jdbc.query("SELECT version_no,key_id,credential_digest,digest_algorithm,created_by,created_at"
                        + " FROM t_secret_version WHERE secret_id=? ORDER BY version_no",
                rows -> {
                    Map<String, Object> version = new LinkedHashMap<>();
                    version.put("versionNo", rows.getLong(1));
                    version.put("keyId", rows.getString(2));
                    version.put("digestAlgorithm", rows.getString(4));
                    version.put("createdBy", rows.getLong(5));
                    version.put("createdAt", rows.getTimestamp(6));
                    version.put("active", Objects.equals(secret.activeVersionNo, rows.getLong(1)));
                    result.add(version);
                }, secretId);
        return result;
    }

    /**
     * Resolves the exact immutable version for a run. The caller has already enforced flow/project
     * ACL; this method only proves the secret is active and the exact version exists.
     */
    public ResolvedSecret resolveVersion(String secretId, long versionNo) {
        requireSecretId(secretId);
        SecretRow secret = requireSecret(secretId);
        if (!ACTIVE.equals(secret.lifecycleState)) {
            throw SecretException.conflict("secret.notActive", "密钥已停用或删除，不能用于运行");
        }
        List<Object[]> rows = jdbc.query("SELECT key_id,cipher_text,credential_digest,digest_algorithm"
                        + " FROM t_secret_version WHERE secret_id=? AND version_no=?",
                (rs, index) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)},
                secretId, versionNo);
        if (rows.size() != 1) throw SecretException.notFound();
        Object[] row = rows.get(0);
        String plaintext = cipher.decrypt((String) row[1], secret.scopeType, secret.scopeId, secretId, versionNo);
        return new ResolvedSecret(secretId, versionNo, (String) row[0], plaintext,
                (String) row[2], (String) row[3]);
    }

    /**
     * Resolves a runtime {@code secretRef} string used by ETL HTTP sources and outbound sinks.
     * Accepted formats:
     * <ul>
     *   <li>{@code secret:<uuid>@<version>} or {@code <uuid>@<version>}</li>
     *   <li>{@code secret:<uuid>} or {@code <uuid>} (active version)</li>
     *   <li>{@code secret://<name>} or {@code secret:<name>} (active version by exact name)</li>
     * </ul>
     */
    public ResolvedSecret resolveReference(String reference) {
        return resolveReference(reference, null);
    }

    /**
     * Resolves a runtime {@code secretRef} enforcing flow-to-secret scope isolation:
     * a GLOBAL flow ({@code flowProjectId == null}) may only access GLOBAL secrets;
     * a project-scoped flow may only access secrets belonging to the exact same project.
     */
    public ResolvedSecret resolveReference(String reference, Long flowProjectId) {
        if (reference == null) throw SecretException.notFound();
        String trimmed = reference.trim();
        if (trimmed.isEmpty()) throw SecretException.notFound();
        if (trimmed.startsWith("secret://")) {
            trimmed = trimmed.substring("secret://".length());
        } else if (trimmed.startsWith("secret:")) {
            trimmed = trimmed.substring("secret:".length());
        }
        Long explicitVersion = null;
        int at = trimmed.lastIndexOf('@');
        if (at > 0 && at < trimmed.length() - 1) {
            String verText = trimmed.substring(at + 1);
            if (verText.matches("[0-9]{1,9}")) {
                explicitVersion = Long.parseLong(verText);
                trimmed = trimmed.substring(0, at);
            }
        }
        if (SECRET_ID.matcher(trimmed).matches()) {
            SecretRow secret = requireSecret(trimmed);
            assertFlowScope(secret, flowProjectId);
            if (explicitVersion != null) return resolveVersion(trimmed, explicitVersion);
            if (!ACTIVE.equals(secret.lifecycleState) || secret.activeVersionNo == null) {
                throw SecretException.conflict("secret.notActive", "密钥已停用或删除，不能用于运行");
            }
            return resolveVersion(secret.id, secret.activeVersionNo);
        }
        String normalized = normalizeName(trimmed);
        String expectedScope = flowProjectId == null ? GLOBAL : PROJECT;
        long expectedScopeId = flowProjectId == null ? 0L : flowProjectId.longValue();
        List<SecretRow> rows = jdbc.query(
                "SELECT id,scope_type,scope_id,name,lifecycle_state,active_version_no,revision,created_at,updated_at"
                        + " FROM t_secret WHERE name=? AND scope_type=? AND scope_id=? AND deleted=0 AND lifecycle_state=?"
                        + " ORDER BY updated_at DESC",
                (rs, index) -> mapRow(rs), normalized, expectedScope, expectedScopeId, ACTIVE);
        if (rows.isEmpty()) throw SecretException.notFound();
        SecretRow match = rows.get(0);
        long versionNo = explicitVersion != null ? explicitVersion
                : (match.activeVersionNo == null ? 1L : match.activeVersionNo);
        return resolveVersion(match.id, versionNo);
    }

    private static void assertFlowScope(SecretRow secret, Long flowProjectId) {
        if (GLOBAL.equals(secret.scopeType)) {
            if (flowProjectId != null) throw SecretException.forbidden();
        } else if (flowProjectId == null || flowProjectId.longValue() != secret.scopeId) {
            throw SecretException.forbidden();
        }
    }

    public static final class ResolvedSecret {
        public final String secretId;
        public final long versionNo;
        public final String keyId;
        public final String plaintext;
        public final String digest;
        public final String digestAlgorithm;

        ResolvedSecret(String secretId, long versionNo, String keyId, String plaintext,
                       String digest, String digestAlgorithm) {
            this.secretId = secretId;
            this.versionNo = versionNo;
            this.keyId = keyId;
            this.plaintext = plaintext;
            this.digest = digest;
            this.digestAlgorithm = digestAlgorithm;
        }
    }

    // ------------------------------------------------------------------ internals

    private void appendVersion(String secretId, long versionNo, String scopeType, long scopeId,
                               String value, Long actorId) {
        String encrypted = cipher.encrypt(scopeType, scopeId, secretId, versionNo, value);
        String digest = cipher.digest(scopeType, scopeId, secretId, versionNo, encrypted);
        if (jdbc.update("INSERT INTO t_secret_version (secret_id,version_no,key_id,cipher_text,"
                        + "credential_digest,digest_algorithm,created_by,created_at)"
                        + " VALUES (?,?,?,?,?,'HMAC-SHA256',?,CURRENT_TIMESTAMP)",
                secretId, versionNo, cipher.activeKeyId(), encrypted, digest, actorId) != 1) {
            throw new IllegalStateException("secret version insert not confirmed");
        }
    }

    private long nextVersion(String secretId) {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM t_secret_version"
                + " WHERE secret_id=?", Long.class, secretId);
        return (max == null ? 0L : max) + 1L;
    }

    private SecretRow lockSecret(String secretId) {
        List<SecretRow> rows = jdbc.query("SELECT id,scope_type,scope_id,name,lifecycle_state,"
                        + "active_version_no,revision,created_at,updated_at FROM t_secret"
                        + " WHERE id=? FOR UPDATE", (rs, index) -> mapRow(rs), secretId);
        if (rows.isEmpty()) throw SecretException.notFound();
        return rows.get(0);
    }

    private SecretRow requireSecret(String secretId) {
        List<SecretRow> rows = jdbc.query("SELECT id,scope_type,scope_id,name,lifecycle_state,"
                        + "active_version_no,revision,created_at,updated_at FROM t_secret"
                        + " WHERE id=? AND deleted=0", (rs, index) -> mapRow(rs), secretId);
        if (rows.isEmpty()) throw SecretException.notFound();
        return rows.get(0);
    }

    private static SecretRow mapRow(java.sql.ResultSet rows) throws java.sql.SQLException {
        SecretRow row = new SecretRow();
        row.id = rows.getString(1);
        row.scopeType = rows.getString(2);
        row.scopeId = rows.getLong(3);
        row.name = rows.getString(4);
        row.lifecycleState = rows.getString(5);
        long active = rows.getLong(6);
        row.activeVersionNo = rows.wasNull() ? null : active;
        row.revision = rows.getLong(7);
        row.createdAt = rows.getTimestamp(8) == null ? 0L : rows.getTimestamp(8).getTime();
        row.updatedAt = rows.getTimestamp(9) == null ? 0L : rows.getTimestamp(9).getTime();
        return row;
    }

    private void appendAudit(Long actorId, String action, String secretId, String name,
                             String scopeType, long scopeId, Long versionNo) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", name);
        detail.put("scopeType", scopeType);
        detail.put("scopeId", scopeId);
        if (versionNo != null) detail.put("versionNo", versionNo);
        audit.append(actorId, action, "SECRET", secretId, detail);
    }

    private void requireAdmin(String globalRole) {
        if (!access.isAdmin(globalRole)) throw SecretException.forbidden();
    }

    private long resolveScope(String scopeType, Long scopeId) {
        if (GLOBAL.equals(scopeType)) return 0L;
        if (!PROJECT.equals(scopeType)) {
            throw SecretException.invalid("secret.invalidScope", "作用域只能是 GLOBAL 或 PROJECT");
        }
        if (scopeId == null || scopeId < 1L) {
            throw SecretException.invalid("secret.invalidScope", "项目作用域必须指定项目");
        }
        access.requireActiveProject(scopeId);
        return scopeId;
    }

    private void requireValue(String value) {
        if (value == null || value.isEmpty()) {
            throw SecretException.invalid("secret.valueRequired", "密钥值不能为空");
        }
    }

    private void requireKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw SecretException.invalid("secret.invalidIdempotencyKey",
                    "缺少有效的 Idempotency-Key（16–64 位字母、数字、下划线或连字符）");
        }
    }

    private void requireRevision(Long revision) {
        if (revision == null || revision < 1L) {
            throw SecretException.invalid("secret.revisionRequired", "缺少有效的 expectedRevision");
        }
    }

    private void requireSecretId(String secretId) {
        if (secretId == null || !SECRET_ID.matcher(secretId).matches()) {
            throw SecretException.notFound();
        }
    }

    static String normalizeName(String name) {
        if (name == null) throw SecretException.invalid("secret.nameRequired", "密钥名称不能为空");
        String normalized = Normalizer.normalize(name.trim(), Normalizer.Form.NFC);
        int bytes = normalized.getBytes(StandardCharsets.UTF_8).length;
        if (normalized.isEmpty() || bytes > 128) {
            throw SecretException.invalid("secret.nameInvalid", "密钥名称必须是 1–128 个 UTF-8 字节");
        }
        return normalized;
    }

    private static SecretException revisionConflict() {
        return SecretException.conflict("secret.revisionConflict", "密钥已被修改，请刷新后重试");
    }

    private Map<String, Object> view(SecretRow row, boolean includeDeletedAt) {
        return view(row.id, row.scopeType, row.scopeId, row.name, row.lifecycleState,
                row.activeVersionNo, row.revision, row.createdAt, row.updatedAt, false);
    }

    private Map<String, Object> view(String id, String scopeType, long scopeId, String name,
                                     String lifecycleState, Long activeVersionNo, long revision,
                                     long createdAt, long updatedAt, boolean replayed) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("secretId", id);
        view.put("scopeType", scopeType);
        view.put("scopeId", scopeId);
        view.put("name", name);
        view.put("lifecycleState", lifecycleState);
        view.put("activeVersionNo", activeVersionNo);
        view.put("revision", revision);
        view.put("createdAt", createdAt);
        view.put("updatedAt", updatedAt);
        view.put("replayed", replayed);
        return view;
    }

    private Map<String, Object> replay(Long actorId, String operation, String key, String hash) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash,response_json"
                        + " FROM t_secret_request WHERE actor_id=? AND operation=? AND idempotency_hash=?",
                actorId, operation, key);
        if (rows.isEmpty()) return null;
        Object storedHash = pick(rows.get(0), "request_hash", "REQUEST_HASH");
        if (!hash.equals(storedHash)) {
            throw SecretException.conflict("secret.idempotencyConflict",
                    "该幂等键已经用于不同的密钥请求");
        }
        Object json = pick(rows.get(0), "response_json", "RESPONSE_JSON");
        if (!(json instanceof String) || ((String) json).trim().isEmpty()) {
            throw SecretException.conflict("secret.requestPending", "该密钥请求尚未完成，请使用相同幂等键重试");
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.configure(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS, true);
            Map<String, Object> result = mapper.readValue((String) json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            result.put("replayed", true);
            return result;
        } catch (Exception invalid) {
            throw new IllegalStateException("stored secret request result is invalid", invalid);
        }
    }

    private void record(Long actorId, String operation, String key, String hash,
                        Map<String, Object> reply) {
        String json;
        try {
            json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(reply);
        } catch (Exception failure) {
            throw new IllegalStateException("secret request serialization failed", failure);
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > 60_000) {
            throw new IllegalStateException("secret response exceeds the bounded allowlist");
        }
        if (jdbc.update("INSERT INTO t_secret_request (id,actor_id,operation,idempotency_hash,"
                        + "request_hash,response_json,created_at) VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                java.util.UUID.randomUUID().toString(), actorId, operation, key, hash, json) != 1) {
            throw new IllegalStateException("secret request record not confirmed");
        }
    }

    private static Object pick(Map<String, Object> row, String... names) {
        for (String name : names) if (row.containsKey(name)) return row.get(name);
        return null;
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(String.format("%02x", b & 255));
            return hex.toString();
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static final class SecretRow {
        String id;
        String scopeType;
        long scopeId;
        String name;
        String lifecycleState;
        Long activeVersionNo;
        long revision;
        long createdAt;
        long updatedAt;
    }
}
