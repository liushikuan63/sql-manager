package com.sqlmanager.service.etl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Durable ETL control plane only: does not connect to source/sink databases or invoke a worker.
 * Each mutating operation owns a real independent transaction. Unique-key losers roll back before
 * reading the winner's persisted response (also on PostgreSQL's aborted-transaction semantics).
 * Roles/authenticated actor IDs and graph/compiler authorization remain the HTTP layer's concern.
 */
@Service
public class EtlFlowStore implements EtlAlertFacts {
    /** Evidence is supplied by the trusted supervisor, never inferred from a missing worker reply. */
    public enum OutcomeEvidence { NONE, COMMIT_CONFIRMED, PRE_COMMIT_ROLLBACK_CONFIRMED, NO_WRITE_ATTEMPT_CONFIRMED,
        TARGET_COMMIT_CONFIRMED, TARGET_NO_WRITE_CONFIRMED }

    private static final int MAX_DEFINITION_BYTES = 1048576;
    private static final int MAX_SNAPSHOT_BYTES = 2097152;
    private static final int MAX_BINDING_BYTES = 65536;
    private static final int MAX_NODES = 500;
    private static final int MAX_TARGETS = 128;
    private static final String MANUAL_RUN_MARKER = "_manualRunV2";
    private static final Set<String> STATES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED", "SUCCEEDED", "FAILED", "CANCELLED",
            "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED")));
    /** EXP-12C: only these transitions emit a terminal notification. */
    private static final Set<String> NOTIFY_TERMINAL = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "SUCCEEDED", "FAILED", "CANCELLED", "PARTIALLY_COMMITTED", "COMMIT_OUTCOME_UNKNOWN")));
    private static final Set<String> SENSITIVE_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "password", "passwd", "pwd", "secret", "clientsecret", "credentials", "credential", "username",
            "token", "accesstoken", "refreshtoken", "apikey", "accesskey", "secretkey", "privatekey",
            "url", "jdbcurl", "connectionurl", "connectionstring")));
    private static final String FLOW_COLUMNS = "id,name,description,revision,definition_hash,create_by,update_by,create_time,update_time";
    private static final String VERSION_COLUMNS = "id,flow_id,version_no,draft_revision,protocol_version,snapshot_hash,create_by,create_time,environment_code,bindings_hash";
    private static final String VERSION_DETAIL_COLUMNS = VERSION_COLUMNS + ",bindings_json";
    private static final String RELEASE_COLUMNS = "id,flow_id,release_no,version_id,version_no,snapshot_hash,definition_hash,protocol_version,source_kind,source_ref,source_commit,source_export_hash,action,previous_release_id,rollback_target_release_id,create_by,create_time";
    private static final String RUN_COLUMNS = "id,flow_id,version_id,version_no,protocol_version,snapshot_hash,parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time,start_time,end_time";
    private static final String STEP_COLUMNS = "id,run_id,node_id,node_kind,status,execution_generation,create_time,update_time";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    /**
     * Optional callback invoked inside the run-creation transaction after the run row, target
     * locks and step rows exist. It exists so v8 can bind exact secret versions atomically; a
     * listener failure rolls the whole run back.
     */
    public interface RunInsertListener {
        void afterRunInserted(String runId, String flowId, String versionId,
                              com.fasterxml.jackson.databind.JsonNode snapshot);
    }

    private volatile RunInsertListener runInsertListener;
    private boolean alertsEnabled;

    @Value("${sql-manager.alerts.terminal-enabled:true}")
    public void setAlertsEnabled(boolean enabled) {
        this.alertsEnabled = enabled;
    }

    public void setRunInsertListener(RunInsertListener listener) {
        this.runInsertListener = listener;
    }
    private final ObjectMapper json;

    /** Construction deliberately performs no SQL. Uses the application's actual transaction manager. */
    public EtlFlowStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper objectMapper) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = Objects.requireNonNull(objectMapper, "objectMapper").copy()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    }

    public Map<String, Object> create(long actorId, String idempotencyKey, String name, String description, JsonNode definition) {
        actor(actorId);
        final String normalizedName = text(name, 200, true);
        final String normalizedDescription = text(description, 2000, false);
        final String definitionText = definitionText(definition);
        final JsonNode frozenDefinition = parse(definitionText);
        ObjectNode body = json.createObjectNode().put("name", normalizedName).put("description", normalizedDescription);
        body.set("definition", frozenDefinition);
        return idempotent(actorId, "CREATE_FLOW", idempotencyKey, contentHash(body, JsonScope.FLOW), "ETL_IDEMPOTENCY_CONFLICT",
                () -> insertFlow(actorId, normalizedName, normalizedDescription, definitionText));
    }

    public Map<String, Object> listFlows(int page, int pageSize) {
        return listFlows(page, pageSize, "");
    }

    public Map<String, Object> listFlows(int page, int pageSize, String query) {
        long offset = pageOffset(page, pageSize);
        final String term = text(query, 120, false).toLowerCase(Locale.ROOT);
        final String pattern = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        final String where = " WHERE LOWER(name) LIKE ? ESCAPE '!' OR LOWER(description) LIKE ? ESCAPE '!'";
        return safely(() -> transaction(() -> page(page, pageSize,
                jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow" + where, Long.class, pattern, pattern),
                jdbc.query("SELECT " + FLOW_COLUMNS + " FROM t_etl_flow" + where + " ORDER BY create_time DESC,id DESC LIMIT ? OFFSET ?",
                        FLOW_ROW, pattern, pattern, pageSize, offset))));
    }

    /** Copy the requested saved revision atomically. Replays retain the original copy after source edits. */
    public Map<String, Object> cloneFlow(long actorId, String flowId, long expectedRevision, String name, String idempotencyKey) {
        actor(actorId);
        final String id = identifier(flowId);
        positive(expectedRevision);
        final String normalizedName = text(name, 120, true);
        String hash = contentHash(json.createObjectNode().put("revision", expectedRevision).put("name", normalizedName));
        return idempotent(actorId, "CLONE:" + id, idempotencyKey, hash, "ETL_IDEMPOTENCY_CONFLICT", () -> {
            Map<String, Object> source = flow(id, true);
            if (number(source, "revision") != expectedRevision) throw error("ETL_REVISION_CONFLICT", 409);
            return insertFlow(actorId, normalizedName, (String) source.get("description"), definitionText((JsonNode) source.get("definition")));
        });
    }

    /** Restore only the definition into a new draft revision. The selected published snapshot stays immutable. */
    public Map<String, Object> restoreVersion(long actorId, String flowId, String versionId, long expectedRevision, String idempotencyKey) {
        actor(actorId);
        final String id = identifier(flowId);
        final String versionIdValue = identifier(versionId);
        positive(expectedRevision);
        if (expectedRevision == Long.MAX_VALUE) throw error("ETL_REVISION_CONFLICT", 409);
        String hash = contentHash(json.createObjectNode().put("revision", expectedRevision).put("versionId", versionIdValue));
        return idempotent(actorId, "RESTORE:" + id, idempotencyKey, hash, "ETL_IDEMPOTENCY_CONFLICT", () -> {
            Map<String, Object> draft = flow(id, true);
            if (number(draft, "revision") != expectedRevision) throw error("ETL_REVISION_CONFLICT", 409);
            // Restore a validated historical definition for editing. Publication and execution recheck it strictly.
            JsonNode snapshot = (JsonNode) version(id, versionIdValue, true,
                    EtlDagContract.Validation.HISTORY_READ).get("snapshot");
            String encoded = definitionText(snapshot.get("definition"));
            jdbc.update("UPDATE t_etl_flow SET definition_json=?,definition_hash=?,revision=?,update_by=?,update_time=? WHERE id=? AND revision=?",
                    encoded, contentHash(parse(encoded), JsonScope.DEFINITION), expectedRevision + 1L, actorId, now(), id, expectedRevision);
            return flow(id, false);
        });
    }

    private Map<String, Object> insertFlow(long actorId, String name, String description, String definition) {
        String id = uuid();
        Timestamp timestamp = now();
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,create_by,update_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, name, description, 1L, definition, contentHash(parse(definition), JsonScope.DEFINITION), actorId, actorId, timestamp, timestamp);
        return flow(id, false);
    }

    public Map<String, Object> getFlow(String flowId) {
        final String id = identifier(flowId);
        return safely(() -> transaction(() -> flow(id, false)));
    }

    /** CAS validation read, not graph validation. Compiler validates this immutable returned copy. */
    public Map<String, Object> getDraftForValidation(String flowId, long expectedRevision) {
        final String id = identifier(flowId);
        positive(expectedRevision);
        return safely(() -> transaction(() -> {
            Map<String, Object> result = flow(id, false);
            if (number(result, "revision") != expectedRevision) { throw error("ETL_REVISION_CONFLICT", 409); }
            return result;
        }));
    }

    void authorizeTableConnections(String flowId, long actorId, JsonNode references) {
        actor(actorId);
        if (references == null || !references.isArray() || references.size() == 0) throw error("ETL_CONNECTION_CHANGED", 409);
        List<String> roles = jdbc.queryForList("SELECT role FROM t_sys_user WHERE id=? AND status=1 AND deleted=0", String.class, actorId);
        if (roles.size() != 1) throw error("ETL_AUTH_REQUIRED", 403);
        String role = roles.get(0);
        Set<Long> ids = new TreeSet<>();
        for (JsonNode reference : references) {
            JsonNode id = reference.path("id");
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0L) throw error("ETL_CONNECTION_CHANGED", 409);
            ids.add(id.longValue());
        }
        // A schedule is not a permanent grant: re-read both global and project roles for its owner.
        com.sqlmanager.service.ProjectAccessService access = new com.sqlmanager.service.ProjectAccessService(jdbc);
        try {
            access.requireOperator(role);
            Long project = flowProjectId(flowId);
            if (project != null) {
                access.requireWrite(project, actorId, role);
                access.requireDataSourcesInProject(project, ids, actorId, role);
            } else if (!access.isAdmin(role)) {
                for (Long id : ids) {
                    Long owner = access.resolveReadableProjectForDataSources(Collections.singleton(id), actorId, role);
                    if (owner != null) access.requireWrite(owner, actorId, role);
                }
            }
        } catch (com.sqlmanager.common.security.ProjectAccessException denied) {
            throw error(denied.getStatus() == 404 ? "ETL_NOT_FOUND" : "ETL_AUTH_REQUIRED", denied.getStatus());
        }
    }

    /** Lock the saved revision, and reuse the existing request ledger on a duplicate confirmation. */
    ObjectNode createTargetTable(long actorId, String flowId, long expectedRevision, String key,
                                 String environment, String nodeId, String planHash,
                                 Function<JsonNode, ObjectNode> create) {
        actor(actorId);
        String id = identifier(flowId);
        positive(expectedRevision);
        ObjectNode input = json.createObjectNode().put("revision", expectedRevision).put("environment", environment)
                .put("nodeId", nodeId).put("planHash", planHash);
        Map<String, Object> result = idempotent(actorId, "TABLE:" + id, key, contentHash(input),
                "ETL_IDEMPOTENCY_CONFLICT", () -> {
                    Map<String, Object> draft = flow(id, true);
                    if (number(draft, "revision") != expectedRevision) throw error("ETL_REVISION_CONFLICT", 409);
                    ObjectNode created = create.apply(((JsonNode) draft.get("definition")).deepCopy());
                    return map("id", id, "target", created);
                });
        if (!id.equals(result.get("id")) || !(result.get("target") instanceof ObjectNode)) {
            throw error("ETL_STORE_UNAVAILABLE", 503);
        }
        return (ObjectNode) result.get("target");
    }

    public Map<String, Object> updateDraft(long actorId, String flowId, long expectedRevision, String name, String description, JsonNode definition) {
        actor(actorId);
        final String id = identifier(flowId);
        positive(expectedRevision);
        if (expectedRevision == Long.MAX_VALUE) { throw error("ETL_REVISION_CONFLICT", 409); }
        final String normalizedName = text(name, 200, true);
        final String normalizedDescription = text(description, 2000, false);
        final String encoded = definitionText(definition);
        final String hash = contentHash(parse(encoded), JsonScope.DEFINITION);
        return safely(() -> transaction(() -> {
            int changed = jdbc.update("UPDATE t_etl_flow SET name=?,description=?,definition_json=?,definition_hash=?,revision=?,update_by=?,update_time=? WHERE id=? AND revision=?",
                    normalizedName, normalizedDescription, encoded, hash, expectedRevision + 1L, actorId, now(), id, expectedRevision);
            if (changed != 1) {
                if (jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow WHERE id=?", Long.class, id) == 0L) { throw error("ETL_NOT_FOUND", 404); }
                throw error("ETL_REVISION_CONFLICT", 409);
            }
            return flow(id, false);
        }));
    }

    public Map<String, Object> listVersions(String flowId, int page, int pageSize) {
        final String id = identifier(flowId);
        long offset = pageOffset(page, pageSize);
        return safely(() -> transaction(() -> {
            requireFlow(id);
            return page(page, pageSize, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow_version WHERE flow_id=?", Long.class, id),
                    jdbc.query("SELECT " + VERSION_COLUMNS + " FROM t_etl_flow_version WHERE flow_id=? ORDER BY create_time DESC,id DESC LIMIT ? OFFSET ?",
                            (row, index) -> exposeBinding(VERSION_ROW.mapRow(row, index), false), id, pageSize, offset));
        }));
    }

    public Map<String, Object> getVersion(String flowId, String versionId) {
        final String flow = identifier(flowId);
        final String version = identifier(versionId);
        return safely(() -> transaction(() -> version(flow, version, true, EtlDagContract.Validation.HISTORY_READ)));
    }

    /** Latest immutable published version by version_no, never by wall-clock time. Null when none. */
    public Map<String, Object> latestVersion(String flowId) {
        final String id = identifier(flowId);
        return safely(() -> transaction(() -> {
            requireFlow(id);
            List<String> latest = jdbc.query("SELECT id FROM t_etl_flow_version WHERE flow_id=? ORDER BY version_no DESC,id DESC LIMIT 1",
                    (row, index) -> row.getString(1), id);
            return latest.isEmpty() ? null : version(id, latest.get(0), true, EtlDagContract.Validation.HISTORY_READ);
        }));
    }

    /** Canonical definition hash shared by promotion diff and release records. */
    public String definitionHash(JsonNode definition) {
        if (definition == null || !definition.isObject()) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return contentHash(definition, JsonScope.DEFINITION);
    }

    /** Receives an isolated locked draft only on first publication; replay never calls the compiler. */
    public Map<String, Object> publish(long actorId, String flowId, long expectedRevision, String idempotencyKey, Function<JsonNode, JsonNode> snapshotFactory) {
        return publish(actorId, flowId, expectedRevision, idempotencyKey, null, snapshotFactory);
    }

    /**
     * EXP-08B: the deployment environment is frozen with the version. A null environment keeps the
     * legacy shape for callers that predate environment bindings.
     */
    public Map<String, Object> publish(long actorId, String flowId, long expectedRevision, String idempotencyKey,
                                       EtlEnvironment environment, Function<JsonNode, JsonNode> snapshotFactory) {
        return publish(actorId, flowId, expectedRevision, idempotencyKey, environment, false, snapshotFactory);
    }

    /**
     * EXP-14A: publication also freezes the candidate schema and its diff against the flow's latest
     * published version. Both row sets are written inside this same transaction, so an
     * {@code INCOMPATIBLE} verdict that the caller did not acknowledge leaves no version, no schema
     * snapshot and no diff behind.
     */
    public Map<String, Object> publish(long actorId, String flowId, long expectedRevision, String idempotencyKey,
                                       EtlEnvironment environment, boolean acknowledgeIncompatible,
                                       Function<JsonNode, JsonNode> snapshotFactory) {
        actor(actorId);
        final String id = identifier(flowId);
        positive(expectedRevision);
        if (snapshotFactory == null) { throw error("ETL_INVALID_ARGUMENT", 400); }
        // The acknowledgement only enters the request identity when it is set, so an existing
        // Idempotency-Key recorded before EXP-14A still replays instead of becoming a conflict.
        ObjectNode request = json.createObjectNode().put("revision", expectedRevision);
        if (acknowledgeIncompatible) { request.put("acknowledgeIncompatible", true); }
        String requestHash = contentHash(request);
        return idempotent(actorId, "PUBLISH:" + id, idempotencyKey, requestHash, "ETL_REVISION_CONFLICT", () -> {
            Map<String, Object> draft = flow(id, true);
            List<Map<String, Object>> existing = jdbc.query("SELECT " + VERSION_DETAIL_COLUMNS + " FROM t_etl_flow_version WHERE flow_id=? AND draft_revision=?",
                    VERSION_DETAIL_ROW, id, expectedRevision);
            if (!existing.isEmpty()) {
                Map<String, Object> replayed = exposeBinding(existing.get(0), true);
                // Replay returns exactly the persisted response shape: the summary is rebuilt from the
                // stored diff rows, so a replay never re-derives a verdict from a re-compiled draft.
                replayed.put("schemaDiff", schemaSummary((String) replayed.get("id")));
                return replayed;
            }
            if (number(draft, "revision") != expectedRevision) { throw error("ETL_REVISION_CONFLICT", 409); }
            JsonNode supplied;
            try { supplied = snapshotFactory.apply(((JsonNode) draft.get("definition")).deepCopy()); }
            catch (EtlFlowException safeFailure) { throw safeFailure; }
            catch (RuntimeException unsafeFailure) { throw error("ETL_INVALID_SNAPSHOT", 422); }
            String encoded = encode(supplied, MAX_SNAPSHOT_BYTES, JsonScope.SNAPSHOT);
            JsonNode frozen = parse(encoded);
            inspectSnapshot(frozen, "ETL_INVALID_SNAPSHOT", 422, EtlDagContract.Validation.PUBLICATION);
            if (!contentHash((JsonNode) draft.get("definition"), JsonScope.DEFINITION).equals(contentHash(frozen.get("definition"), JsonScope.DEFINITION))) {
                throw error("ETL_INVALID_SNAPSHOT", 422);
            }
            long previous = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM t_etl_flow_version WHERE flow_id=?", Long.class, id);
            if (previous == Long.MAX_VALUE) { throw error("ETL_STORE_UNAVAILABLE", 503); }
            // Baseline is the flow's latest published version by version_no, never by wall clock.
            Map<String, Object> baseline = previous == 0L ? null : baselineVersion(id, previous);
            Map<String, EtlSchemaDiff.NodeSchema> baseSchemas = baseline == null
                    ? Collections.<String, EtlSchemaDiff.NodeSchema>emptyMap()
                    : EtlSchemaDiff.schemas((JsonNode) baseline.get("snapshot"), false);
            Map<String, EtlSchemaDiff.NodeSchema> candidateSchemas = EtlSchemaDiff.schemas(frozen, false);
            EtlSchemaDiff.Result diff = baseline == null
                    ? EtlSchemaDiff.firstPublication(candidateSchemas)
                    : EtlSchemaDiff.compare(baseSchemas, candidateSchemas, EtlSchemaDiff.MAX_LIMIT);
            if (EtlSchemaDiff.INCOMPATIBLE.equals(diff.verdict) && !acknowledgeIncompatible) {
                throw error("ETL_SCHEMA_INCOMPATIBLE", 409);
            }
            String bindingsJson = null, bindingsHash = null, environmentCode = null;
            if (environment != null) {
                ObjectNode binding = EtlEnvironmentBinding.describe((JsonNode) draft.get("definition"), frozen, environment);
                bindingsJson = encode(binding, MAX_BINDING_BYTES, JsonScope.VALUE);
                bindingsHash = sha256(bindingsJson);
                environmentCode = environment.getCode();
            }
            String versionId = uuid();
            Timestamp created = now();
            String snapshotHash = sha256(encoded);
            jdbc.update("INSERT INTO t_etl_flow_version (id,flow_id,version_no,draft_revision,protocol_version,snapshot_json,snapshot_hash,create_by,create_time,environment_code,bindings_json,bindings_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    versionId, id, previous + 1L, expectedRevision, frozen.get("protocolVersion").intValue(),
                    encoded, snapshotHash, actorId, created, environmentCode, bindingsJson, bindingsHash);
            persistSchema(id, versionId, expectedRevision, baseline, candidateSchemas, diff, created);
            persistLineage(id, versionId, snapshotHash, frozen, created);
            Map<String, Object> published = version(id, versionId, false);
            published.put("schemaDiff", summaryNode(diff.verdict, diff.changeCount()));
            return published;
        });
    }

    /** The published version a candidate is compared against: identity plus its frozen snapshot. */
    private Map<String, Object> baselineVersion(String flow, long versionNo) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id,snapshot_json FROM t_etl_flow_version WHERE flow_id=? AND version_no=?",
                (row, index) -> map("id", row.getString(1), "snapshot", parse(row.getString(2))), flow, versionNo);
        if (rows.isEmpty()) { throw error("ETL_STORE_UNAVAILABLE", 503); }
        return rows.get(0);
    }

    /**
     * EXP-14A: one snapshot row per schema-bearing node plus one diff row per compared node. Both
     * tables are append-only and keyed by the new version, so the same revision cannot duplicate them.
     */
    private void persistSchema(String flow, String versionId, long revision, Map<String, Object> baseline,
                               Map<String, EtlSchemaDiff.NodeSchema> candidateSchemas, EtlSchemaDiff.Result diff,
                               Timestamp created) {
        for (EtlSchemaDiff.NodeSchema schema : candidateSchemas.values()) {
            jdbc.update("INSERT INTO t_etl_schema_snapshot (id,flow_id,version_id,node_id,node_role,schema_hash,fields_json,field_count,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                    uuid(), flow, versionId, schema.nodeId, schema.nodeRole, schema.schemaHash,
                    schema.fieldsJson(), schema.fieldCount(), created);
        }
        if (candidateSchemas.isEmpty() && diff.byNode.isEmpty()) { return; }
        String baseVersionId = baseline == null ? null : (String) baseline.get("id");
        Map<String, EtlSchemaDiff.NodeSchema> baseSchemas = baseline == null
                ? Collections.<String, EtlSchemaDiff.NodeSchema>emptyMap()
                : EtlSchemaDiff.schemas((JsonNode) baseline.get("snapshot"), false);
        TreeSet<String> nodeIds = new TreeSet<>();
        nodeIds.addAll(baseSchemas.keySet());
        nodeIds.addAll(candidateSchemas.keySet());
        for (String nodeId : nodeIds) {
            EtlSchemaDiff.NodeSchema before = baseSchemas.get(nodeId);
            EtlSchemaDiff.NodeSchema after = candidateSchemas.get(nodeId);
            String role = after == null ? before.nodeRole : after.nodeRole;
            List<Map<String, Object>> changes = diff.byNode.get(nodeId);
            if (changes == null) { changes = Collections.emptyList(); }
            ArrayNode encoded = json.createArrayNode();
            for (Map<String, Object> change : changes) { encoded.add(json.valueToTree(change)); }
            jdbc.update("INSERT INTO t_etl_schema_diff (id,flow_id,base_version_id,candidate_version_id,candidate_revision,node_id,node_role,base_schema_hash,candidate_schema_hash,policy_version,verdict,changes_json,change_count,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    uuid(), flow, baseVersionId, versionId, revision, nodeId, role,
                    before == null ? null : before.schemaHash,
                    after == null ? null : after.schemaHash,
                    EtlSchemaDiff.POLICY_VERSION, diff.nodeVerdicts.get(nodeId),
                    encoded.toString(), changes.size(), created);
        }
    }

    /**
     * Persisted diff identity of one version. A version published before EXP-14A has no rows and is
     * reported as COMPATIBLE with zero changes rather than as an error.
     */
    public Map<String, Object> schemaSummary(String versionId) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT verdict,change_count FROM t_etl_schema_diff WHERE candidate_version_id=?",
                (row, index) -> map("verdict", row.getString(1), "count", row.getInt(2)), versionId);
        String verdict = EtlSchemaDiff.COMPATIBLE;
        int changes = 0;
        for (Map<String, Object> row : rows) {
            changes += (int) number(row, "count");
            String value = (String) row.get("verdict");
            if (EtlSchemaDiff.INCOMPATIBLE.equals(value)) { verdict = EtlSchemaDiff.INCOMPATIBLE; }
            else if (EtlSchemaDiff.REVIEW_REQUIRED.equals(value) && !EtlSchemaDiff.INCOMPATIBLE.equals(verdict)) {
                verdict = EtlSchemaDiff.REVIEW_REQUIRED;
            }
        }
        return summaryNode(verdict, changes);
    }

    /**
     * Publication summary. It is a plain map with a {@code Long} count because an idempotent replay
     * rebuilds the response from persisted JSON: a map keeps both responses structurally equal, while
     * a JSON node would come back with exact-big-integer numerics and compare unequal.
     */
    static Map<String, Object> summaryNode(String verdict, long changes) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("policyVersion", EtlSchemaDiff.POLICY_VERSION);
        summary.put("verdict", verdict);
        summary.put("changeCount", changes);
        return summary;
    }

    /**
     * EXP-14B: the version's field lineage is derived once, inside this publication transaction, from
     * the very snapshot being frozen, so the edges and the version can never disagree. An
     * unresolvable plan persists one {@code NONE} marker row instead of an empty set: a later read
     * then reports {@code UNAVAILABLE}/{@code PLAN_UNRESOLVABLE} and can never present "no edges" as
     * "no lineage". The marker is not a field edge, so no query can return it as a dependency.
     */
    private void persistLineage(String flow, String versionId, String snapshotHash, JsonNode snapshot, Timestamp created) {
        EtlLineage.Result lineage = EtlLineage.derive(snapshot);
        if (lineage.isUnavailable()) {
            jdbc.update("INSERT INTO t_etl_lineage_edge (id,version_id,snapshot_hash,run_id,execution_generation,from_node,from_field,to_node,to_field,edge_kind,collection_state,policy_version,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    uuid(), versionId, snapshotHash, null, null, EtlLineage.MARKER_FIELD, EtlLineage.MARKER_FIELD,
                    EtlLineage.MARKER_FIELD, EtlLineage.MARKER_FIELD, EtlLineage.NONE, EtlLineage.UNAVAILABLE,
                    EtlLineage.POLICY_VERSION, created);
            return;
        }
        for (EtlLineage.Edge edge : lineage.edges) {
            jdbc.update("INSERT INTO t_etl_lineage_edge (id,version_id,snapshot_hash,run_id,execution_generation,from_node,from_field,to_node,to_field,edge_kind,collection_state,policy_version,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    uuid(), versionId, snapshotHash, null, null, edge.fromNode, edge.fromField, edge.toNode,
                    edge.toField, edge.kind, EtlLineage.STATIC_DERIVED, EtlLineage.POLICY_VERSION, created);
        }
    }

    /**
     * EXP-14B read-only lineage of one published version. An absent {@code versionId} selects the
     * flow's latest version by {@code version_no}, never by wall clock. The read is a separate
     * read-only transaction: no run, step or lock row is touched and a failure changes no state.
     */
    public Map<String, Object> flowLineage(String flowId, String versionId, EtlLineageStore.Query query) {
        final String id = identifier(flowId);
        final String requested = versionId == null ? null : identifier(versionId);
        if (query == null) { throw error("ETL_LINEAGE_INVALID_QUERY", 400); }
        return safely(() -> readOnlyTransaction(() -> {
            requireFlow(id);
            Map<String, Object> published;
            if (requested != null) {
                published = version(id, requested, true, EtlDagContract.Validation.HISTORY_READ);
            } else {
                List<String> latest = jdbc.query(
                        "SELECT id FROM t_etl_flow_version WHERE flow_id=? ORDER BY version_no DESC,id DESC LIMIT 1",
                        (row, index) -> row.getString(1), id);
                if (latest.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
                published = version(id, latest.get(0), true, EtlDagContract.Validation.HISTORY_READ);
            }
            return lineageView(id, published, query, null);
        }));
    }

    /**
     * EXP-14B read-only lineage of one run. The run's own frozen version identity is checked against
     * the version row before any edge is returned, so a run can never display another version's
     * lineage. Lineage is plan metadata: it is never commit evidence, so {@code committed} stays
     * false even for a {@code SUCCEEDED} run.
     */
    public Map<String, Object> runLineage(String runId, EtlLineageStore.Query query) {
        final String id = identifier(runId);
        if (query == null) { throw error("ETL_LINEAGE_INVALID_QUERY", 400); }
        return safely(() -> readOnlyTransaction(() -> {
            Map<String, Object> current = run(id, false);
            String hash = (String) current.get("snapshotHash");
            if (hash == null || !hash.matches("[0-9a-f]{64}")) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
            Map<String, Object> published = version((String) current.get("flowId"), (String) current.get("versionId"),
                    true, EtlDagContract.Validation.HISTORY_READ);
            // Same triple comparison as the owning snapshot: hash, version number and protocol.
            if (!hash.equals(published.get("snapshotHash"))
                    || number(current, "versionNo") != number(published, "versionNo")
                    || number(current, "protocolVersion") != number(published, "protocolVersion")) {
                throw error("ETL_SNAPSHOT_CORRUPT", 503);
            }
            return lineageView((String) current.get("flowId"), published, query, current);
        }));
    }

    /**
     * Persisted edge set of one version, verified against that version's hash. A row whose hash or
     * collection state disagrees is corruption, not a smaller graph: it is
     * {@code ETL_LINEAGE_UNAVAILABLE} rather than a silently filtered answer.
     */
    private Map<String, Object> lineageView(String flow, Map<String, Object> published,
                                            EtlLineageStore.Query query, Map<String, Object> run) {
        String versionId = (String) published.get("id");
        String hash = (String) published.get("snapshotHash");
        if (versionId == null || hash == null || !hash.matches("[0-9a-f]{64}")) {
            throw error("ETL_SNAPSHOT_CORRUPT", 503);
        }
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT from_node,from_field,to_node,to_field,edge_kind,collection_state,snapshot_hash"
                        + " FROM t_etl_lineage_edge WHERE version_id=? ORDER BY from_node,from_field,to_node,to_field,edge_kind",
                (row, index) -> map("fromNode", row.getString(1), "fromField", row.getString(2),
                        "toNode", row.getString(3), "toField", row.getString(4), "kind", row.getString(5),
                        "state", row.getString(6), "hash", row.getString(7)), versionId);
        List<EtlLineage.Edge> edges = new ArrayList<>();
        boolean marker = false;
        for (Map<String, Object> row : rows) {
            if (!hash.equals(row.get("hash"))) { throw error("ETL_LINEAGE_UNAVAILABLE", 503); }
            String kind = (String) row.get("kind");
            String state = (String) row.get("state");
            if (EtlLineage.NONE.equals(kind)) {
                if (!EtlLineage.UNAVAILABLE.equals(state) || marker) { throw error("ETL_LINEAGE_UNAVAILABLE", 503); }
                marker = true;
                continue;
            }
            if (!EtlLineage.STATIC_DERIVED.equals(state)
                    || !(EtlLineage.PASSTHROUGH.equals(kind) || EtlLineage.MAP.equals(kind)
                    || EtlLineage.CAST.equals(kind) || EtlLineage.DERIVED.equals(kind))) {
                throw error("ETL_LINEAGE_UNAVAILABLE", 503);
            }
            edges.add(new EtlLineage.Edge((String) row.get("fromNode"), (String) row.get("fromField"),
                    (String) row.get("toNode"), (String) row.get("toField"), kind));
        }
        // Three explicit states: recorded edges, a recorded unresolvable plan, and no rows at all
        // (a version published before EXP-14B). None of them is ever reported as an empty graph.
        String state = rows.isEmpty() ? EtlLineage.UNAVAILABLE
                : marker ? EtlLineage.UNAVAILABLE : EtlLineage.STATIC_DERIVED;
        String reason = rows.isEmpty() ? EtlLineage.REASON_NOT_RECORDED
                : marker ? EtlLineage.REASON_PLAN_UNRESOLVABLE : null;
        EtlLineageStore.Page page = EtlLineageStore.page(edges, query);
        Map<String, Object> body = EtlLineageStore.response(flow, versionId, published.get("versionNo"), hash,
                state, reason, edges.size(), query, page);
        if (run != null) {
            body.put("runId", run.get("id"));
            body.put("executionGeneration", run.get("executionGeneration"));
            body.put("runStatus", run.get("status"));
            // Plan metadata is never commit evidence, whatever the run's own terminal state is.
            body.put("committed", false);
        }
        return body;
    }

    /**
     * EXP-08C append-only release record. The row freezes the concrete published version identity;
     * no draft revision is modified. release_no is computed as MAX+1 after locking the flow row, so
     * concurrent publishers of one flow serialize and never duplicate a ledger sequence number.
     */
    public Map<String, Object> release(long actorId, String flowId, long expectedRevision, String versionId,
                                       ReleaseSource source, String idempotencyKey) {
        actor(actorId);
        final String id = identifier(flowId);
        final String version = identifier(versionId);
        positive(expectedRevision);
        final ReleaseSource releaseSource = source == null ? ReleaseSource.manual() : source;
        ObjectNode request = json.createObjectNode().put("expectedRevision", expectedRevision).put("versionId", version);
        request.set("source", releaseSource.describe());
        final String requestHash = contentHash(request);
        return idempotent(actorId, "RELEASE:" + id, idempotencyKey, requestHash, "ETL_RELEASE_CONFLICT", () -> {
            Map<String, Object> draft;
            try { draft = flow(id, true); }
            catch (EtlFlowException missing) {
                if ("ETL_NOT_FOUND".equals(missing.getCode())) { throw error("ETL_RELEASE_NOT_FOUND", 404); }
                throw missing;
            }
            if (number(draft, "revision") != expectedRevision) { throw error("ETL_REVISION_CONFLICT", 409); }
            Map<String, Object> published;
            try { published = version(id, version, true); }
            catch (EtlFlowException missing) {
                if ("ETL_NOT_FOUND".equals(missing.getCode())) { throw error("ETL_RELEASE_NOT_FOUND", 404); }
                throw missing;
            }
            String snapshotHash = (String) published.get("snapshotHash");
            if (!id.equals(published.get("flowId"))) { throw error("ETL_RELEASE_VERSION_MISMATCH", 409); }
            if (snapshotHash == null || !snapshotHash.matches("[0-9a-f]{64}")) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
            JsonNode snapshot = (JsonNode) published.get("snapshot");
            if (snapshot == null || !snapshot.path("definition").isObject()) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
            Map<String, Object> current = latestRelease(id);
            if (current != null && version.equals(current.get("versionId"))) { throw error("ETL_RELEASE_CONFLICT", 409); }
            long releaseNo = nextReleaseNo(id);
            String releaseId = uuid();
            String definitionHash = contentHash(snapshot.path("definition"), JsonScope.DEFINITION);
            jdbc.update("INSERT INTO t_etl_flow_release (id,flow_id,release_no,version_id,version_no,snapshot_hash,definition_hash,protocol_version,source_kind,source_ref,source_commit,source_export_hash,action,previous_release_id,rollback_target_release_id,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    releaseId, id, releaseNo, version, number(published, "versionNo"), snapshotHash, definitionHash,
                    number(published, "protocolVersion"), releaseSource.kind, releaseSource.ref, releaseSource.commit,
                    releaseSource.exportHash, "RELEASE", current == null ? null : current.get("id"), null, actorId, now());
            return releaseRecord(id, releaseId);
        });
    }

    /** Stable release_no DESC pagination plus the current (largest release_no) record identity. */
    public Map<String, Object> listReleases(String flowId, int page, int pageSize) {
        final String id = identifier(flowId);
        long offset = pageOffset(page, pageSize);
        return safely(() -> transaction(() -> {
            requireFlow(id);
            Long total = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow_release WHERE flow_id=?", Long.class, id);
            List<Map<String, Object>> records = jdbc.query("SELECT " + RELEASE_COLUMNS
                            + " FROM t_etl_flow_release WHERE flow_id=? ORDER BY release_no DESC LIMIT ? OFFSET ?",
                    RELEASE_ROW, id, pageSize, offset);
            List<String> current = jdbc.query("SELECT id FROM t_etl_flow_release WHERE flow_id=? ORDER BY release_no DESC LIMIT 1",
                    (row, index) -> row.getString(1), id);
            Map<String, Object> result = page(page, pageSize, total, records);
            result.put("currentReleaseId", current.isEmpty() ? null : current.get(0));
            return result;
        }));
    }

    /**
     * Record-level rollback: append one ROLLBACK row that copies the target RELEASE identity and
     * points the current release pointer at it. No existing flow/version/run/release row is updated
     * or deleted; in-flight runs keep their frozen versionId.
     */
    public Map<String, Object> rollbackRelease(long actorId, String flowId, String releaseId, long expectedRevision,
                                               String idempotencyKey) {
        actor(actorId);
        final String id = identifier(flowId);
        final String targetId = identifier(releaseId);
        positive(expectedRevision);
        final String requestHash = contentHash(json.createObjectNode()
                .put("expectedRevision", expectedRevision).put("targetReleaseId", targetId));
        return idempotent(actorId, "ROLLBACK:" + id, idempotencyKey, requestHash, "ETL_ROLLBACK_CONFLICT", () -> {
            Map<String, Object> draft;
            try { draft = flow(id, true); }
            catch (EtlFlowException missing) {
                if ("ETL_NOT_FOUND".equals(missing.getCode())) { throw error("ETL_RELEASE_NOT_FOUND", 404); }
                throw missing;
            }
            if (number(draft, "revision") != expectedRevision) { throw error("ETL_REVISION_CONFLICT", 409); }
            Map<String, Object> target = releaseRecord(id, targetId);
            if (!"RELEASE".equals(target.get("action"))) { throw error("ETL_RELEASE_INVALID", 422); }
            Map<String, Object> current = latestRelease(id);
            if (current == null) { throw error("ETL_RELEASE_NOT_FOUND", 404); }
            if (targetId.equals(current.get("id"))) { throw error("ETL_RELEASE_CONFLICT", 409); }
            if ("ROLLBACK".equals(current.get("action")) && targetId.equals(current.get("rollbackTargetReleaseId"))) {
                throw error("ETL_ROLLBACK_CONFLICT", 409);
            }
            // Defensive re-read of the immutable version: copied identity must still be self-consistent.
            Map<String, Object> targetVersion = version(id, (String) target.get("versionId"), true);
            if (!id.equals(targetVersion.get("flowId"))) { throw error("ETL_RELEASE_VERSION_MISMATCH", 409); }
            if (number(target, "versionNo") != number(targetVersion, "versionNo")
                    || !Objects.equals(target.get("snapshotHash"), targetVersion.get("snapshotHash"))
                    || number(target, "protocolVersion") != number(targetVersion, "protocolVersion")) {
                throw error("ETL_SNAPSHOT_CORRUPT", 503);
            }
            long releaseNo = nextReleaseNo(id);
            String newId = uuid();
            jdbc.update("INSERT INTO t_etl_flow_release (id,flow_id,release_no,version_id,version_no,snapshot_hash,definition_hash,protocol_version,source_kind,source_ref,source_commit,source_export_hash,action,previous_release_id,rollback_target_release_id,create_by,create_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    newId, id, releaseNo, target.get("versionId"), number(target, "versionNo"), target.get("snapshotHash"),
                    target.get("definitionHash"), number(target, "protocolVersion"), "MANUAL", null, null, null,
                    "ROLLBACK", current.get("id"), targetId, actorId, now());
            return releaseRecord(id, newId);
        });
    }

    /** Admission is checked inside the first-new-request transaction, never on a persisted replay. */
    public Map<String, Object> createRun(long actorId, String flowId, String versionId, String idempotencyKey, Runnable beforeNewRun) {
        return createRun(actorId, flowId, versionId, idempotencyKey, null, beforeNewRun);
    }

    /**
     * Resolved run parameters are frozen on the run row, never written into the immutable snapshot.
     * The idempotency request hash includes their identity so a reused key with different values is
     * a conflict rather than a silent replay of the earlier run.
     */
    public Map<String, Object> createRun(long actorId, String flowId, String versionId, String idempotencyKey,
                                         ResolvedParameters parameters, Runnable beforeNewRun) {
        actor(actorId);
        final String flow = identifier(flowId);
        final String version = identifier(versionId);
        if (beforeNewRun == null) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return idempotent(actorId, EtlScheduleService.runOperation(flow, version, actorId, idempotencyKey),
                idempotencyKey, runRequestHash(version, parameters), "ETL_TARGET_BUSY", () ->
                insertRun(actorId, flow, version, parameters, beforeNewRun, null));
    }

    // AFTER_COMMIT releases target locks before RESULT supplies the cursor. Recheck after all
    // target locks have been acquired, so a waiter cannot miss the previous owner's commit.
    private static final String CHECKPOINT_OP = "WATERMARK_RESULT:";
    private static final String SETTLED = "{\"settled\":true}";

    private void requireCheckpointSettled(Map<String, Object> published) {
        JsonNode source = ((JsonNode) published.get("snapshot")).at("/plan/source");
        if (!source.has("watermarkMode")) return;
        String operation = CHECKPOINT_OP + published.get("id");
        List<String> previous = jdbc.queryForList("SELECT response_json FROM t_etl_request WHERE id=? AND operation=? FOR UPDATE",
                String.class, sha256(operation), operation);
        if (!previous.isEmpty() && !SETTLED.equals(previous.get(0))) throw error("ETL_WATERMARK_UNCONFIRMED", 409);
    }

    private String checkpointIntent(Map<String, Object> run) {
        return json.createObjectNode().put("runId", (String) run.get("id"))
                .put("generation", number(run, "executionGeneration")).toString();
    }

    /** One control row per version. Commit this intent with the terminal fact, not in a later callback. */
    private void markCheckpointPending(Map<String, Object> run, JsonNode snapshot) {
        if (!snapshot.at("/plan/source").has("watermarkMode")) return;
        String operation = CHECKPOINT_OP + run.get("versionId");
        String id = sha256(operation);
        String body = checkpointIntent(run);
        if (jdbc.update("UPDATE t_etl_request SET actor_id=?,response_json=?,create_time=?"
                        + " WHERE id=? AND operation=? AND request_hash=? AND response_json=?",
                number(run, "createBy"), body, now(), id, operation, run.get("snapshotHash"), SETTLED) == 0) {
            jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time)"
                            + " VALUES(?,?,?,?,?,?,?)", id, number(run, "createBy"), operation, id,
                    run.get("snapshotHash"), body, now());
        }
    }

    private boolean pendingCheckpoint(Map<String, Object> run) {
        String operation = CHECKPOINT_OP + run.get("versionId");
        return !jdbc.queryForList("SELECT 1 FROM t_etl_request WHERE id=? AND operation=? AND request_hash=? AND response_json=?",
                Integer.class, sha256(operation), operation, run.get("snapshotHash"), checkpointIntent(run)).isEmpty();
    }

    /** Called only after a verified RESULT and successful ledger CAS, or a verified empty input. */
    void confirmCheckpoint(Map<String, Object> run) {
        String operation = CHECKPOINT_OP + run.get("versionId");
        int changed = jdbc.update("UPDATE t_etl_request SET response_json=? WHERE id=? AND operation=? AND actor_id=?"
                        + " AND request_hash=? AND response_json=?", SETTLED, sha256(operation), operation,
                number(run, "createBy"), run.get("snapshotHash"), checkpointIntent(run));
        if (changed != 1) throw error("ETL_WATERMARK_CONFLICT", 409);
    }

    private String runRequestHash(String version, ResolvedParameters parameters) {
        ObjectNode request = json.createObjectNode().put("versionId", version);
        if (parameters != null) {
            request.set("parameters", parameters.values.deepCopy());
            request.put("parametersHash", parameters.hash);
        }
        return contentHash(request);
    }

    /** A rerun is scoped to its parent UUID, not to a flow or to a user-supplied key prefix. */
    Map<String, Object> createRerun(long actorId, String flowId, String versionId, String idempotencyKey,
                                     ResolvedParameters parameters, Runnable beforeNewRun, String rerunOf) {
        actor(actorId);
        String flow = identifier(flowId);
        String version = identifier(versionId);
        String original = identifier(rerunOf);
        if (beforeNewRun == null) { throw error("ETL_INVALID_ARGUMENT", 400); }
        String key = text(idempotencyKey, 128, true);
        String requestHash = runRequestHash(version, parameters);
        return idempotent(actorId, "RERUN:" + original, key, requestHash, "ETL_TARGET_BUSY", () -> {
            Map<String, Object> parent = run(original, true);
            Object status = parent.get("status");
            if (!("SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status))
                    || !flow.equals(parent.get("flowId")) || !version.equals(parent.get("versionId"))
                    || !Objects.equals(parameters == null ? null : parameters.hash, parent.get("parametersHash"))) {
                throw error("ETL_RUN_RERUN_CONFLICT", 409);
            }
            Map<String, Object> legacy = legacyRerun(actorId, key, requestHash, parent);
            if (legacy != null) return legacy;
            return insertRun(actorId, flow, version, parameters, beforeNewRun, parent);
        });
    }

    private Map<String, Object> insertRun(long actorId, String flow, String version,
                                         ResolvedParameters frozenParameters, Runnable beforeNewRun,
                                         Map<String, Object> parent) {
        try { beforeNewRun.run(); }
        catch (EtlFlowException safeFailure) { throw safeFailure; }
        catch (RuntimeException unsafeFailure) { throw error("ETL_RUN_ADMISSION_FAILED", 503); }
        Map<String, Object> published = version(flow, version, true);
        Snapshot snapshot = inspectSnapshot((JsonNode) published.get("snapshot"), "ETL_SNAPSHOT_CORRUPT", 503);
        String runId = uuid();
        Timestamp now = now();
        jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                runId, flow, version, published.get("versionNo"), published.get("protocolVersion"),
                published.get("snapshotHash"), frozenParameters == null ? null : frozenParameters.values.toString(),
                frozenParameters == null ? null : frozenParameters.hash, "QUEUED", 1L, actorId, now, now);
        for (String target : snapshot.targets) {
            jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time) VALUES(?,?,?,?,?)",
                    target, target, runId, 1L, now);
        }
        requireCheckpointSettled(published);
        for (Map.Entry<String, String> node : snapshot.nodes.entrySet()) {
            jdbc.update("INSERT INTO t_etl_step_run (id,run_id,node_id,node_kind,status,execution_generation,create_time,update_time) VALUES(?,?,?,?,?,?,?,?)",
                    uuid(), runId, node.getKey(), node.getValue(), "QUEUED", 1L, now, now);
        }
        // Bind exactly one origin before listeners and before any terminal result can be observed.
        if (parent == null) {
            EtlScheduleService.bindScheduledRun(jdbc, runId, flow, version);
        } else {
            if (!Objects.equals(parent.get("snapshotHash"), published.get("snapshotHash"))) {
                throw error("ETL_RUN_RERUN_CONFLICT", 409);
            }
            if (jdbc.update("INSERT INTO t_etl_run_rerun (run_id,rerun_of_run_id,original_version_id,"
                            + "original_snapshot_hash,original_parameters_hash,create_by,create_time) VALUES(?,?,?,?,?,?,?)",
                    runId, parent.get("id"), version, parent.get("snapshotHash"), parent.get("parametersHash"),
                    actorId, now) != 1) throw error("ETL_STORE_UNAVAILABLE", 503);
        }
        if (runInsertListener != null) {
            runInsertListener.afterRunInserted(runId, flow, version, (JsonNode) published.get("snapshot"));
        }
        return run(runId, false);
    }

    public Map<String, Object> listRuns(String flowId, int page, int pageSize) {
        final String id = identifier(flowId);
        long offset = pageOffset(page, pageSize);
        return safely(() -> transaction(() -> {
            requireFlow(id);
            return page(page, pageSize, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run WHERE flow_id=?", Long.class, id),
                    jdbc.query("SELECT " + RUN_COLUMNS + " FROM t_etl_run WHERE flow_id=? ORDER BY create_time DESC,id DESC LIMIT ? OFFSET ?",
                            (row, index) -> exposeParameters(RUN_ROW.mapRow(row, index)), id, pageSize, offset));
        }));
    }

    /** Shared run metadata only. Artifact ownership is enforced by the artifact access service. */
    public Map<String, Object> listRuns(int page, int pageSize, String status, String flowId, String query) {
        long offset = pageOffset(page, pageSize);
        final String state = text(status, 32, false);
        if (!state.isEmpty() && !STATES.contains(state)) { throw error("ETL_INVALID_ARGUMENT", 400); }
        String requestedFlow = text(flowId, 36, false);
        final String flow = requestedFlow.isEmpty() ? "" : identifier(requestedFlow);
        if (query != null && query.length() > 120) { throw error("ETL_INVALID_ARGUMENT", 400); }
        final String term = text(query, 120, false).toLowerCase(Locale.ROOT);
        StringBuilder filter = new StringBuilder();
        List<Object> parameters = new ArrayList<>();
        if (!state.isEmpty()) {
            filter.append(" AND r.status=?");
            parameters.add(state);
        }
        if (!flow.isEmpty()) {
            filter.append(" AND r.flow_id=?");
            parameters.add(flow);
        }
        if (!term.isEmpty()) {
            String pattern = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            filter.append(" AND (LOWER(f.name) LIKE ? ESCAPE '!' OR LOWER(r.id) LIKE ? ESCAPE '!')");
            parameters.add(pattern);
            parameters.add(pattern);
        }
        final String from = " FROM t_etl_run r JOIN t_etl_flow f ON f.id=r.flow_id WHERE 1=1" + filter;
        final Object[] countParameters = parameters.toArray();
        parameters.add(pageSize);
        parameters.add(offset);
        final Object[] pageParameters = parameters.toArray();
        TransactionTemplate listing = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        listing.setReadOnly(true);
        // Keep the count and records on one snapshot when another actor starts a run between the reads.
        listing.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return safely(() -> listing.execute(transaction -> page(page, pageSize,
                jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class, countParameters),
                jdbc.query("SELECT r." + RUN_COLUMNS.replace(",", ",r.") + ",f.name AS flow_name" + from
                                + " ORDER BY r.create_time DESC,r.id DESC LIMIT ? OFFSET ?", (row, index) -> {
                            Map<String, Object> result = exposeParameters(RUN_ROW.mapRow(row, index));
                            result.put("flowName", row.getString("flow_name"));
                            return result;
                        }, pageParameters))));
    }

    public Map<String, Object> getRun(String runId) {
        final String id = identifier(runId);
        return safely(() -> transaction(() -> run(id, false)));
    }

    static boolean terminalForReconciliation(String status) {
        // Notification states also include partial / unknown commits; neither is settled for a new report.
        return "SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status);
    }

    /** Only the local report write belongs in this lock; endpoint scans have already finished. */
    <T> T publishReconciliation(String runId, long generation, String hash, String status, Supplier<T> publish) {
        final String id = identifier(runId);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (!terminalForReconciliation(status) || !status.equals(current.get("status"))
                    || generation != number(current, "executionGeneration")
                    || hash == null || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_RECONCILE_CONFLICT", 409);
            }
            return publish.get();
        }));
    }

    /** Internal projection only. Serialize with transitions and RESULT writes on the parent row. */
    @Override
    public Map<String, Object> getRunFacts(String runId) {
        final String id = identifier(runId);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            List<String> origins = jdbc.queryForList("SELECT rerun_of_run_id FROM t_etl_run_rerun WHERE run_id=?",
                    String.class, id);
            if (!origins.isEmpty()) current.put("rerunOfRunId", origins.get(0));
            List<String> schedules = jdbc.queryForList("SELECT DISTINCT schedule_id FROM t_etl_schedule_slot"
                    + " WHERE run_id=? AND status='TRIGGERED'", String.class, id);
            if (schedules.size() == 1) current.put("scheduleId", schedules.get(0));
            if (!NOTIFY_TERMINAL.contains(current.get("status"))) return Collections.unmodifiableMap(current);

            long generation = number(current, "executionGeneration");
            String hash = (String) current.get("snapshotHash");
            JsonNode snapshot = owningSnapshot(current, hash);
            List<ObjectNode> summaries = jdbc.query("SELECT id,execution_generation,snapshot_hash,summary_json"
                            + " FROM t_etl_run_result WHERE id=? AND execution_generation=? AND snapshot_hash=?",
                    (row, index) -> readResultSummary(current, row.getString("id"), row.getLong("execution_generation"),
                            row.getString("snapshot_hash"), row.getString("summary_json")), id, generation, hash);
            if (summaries.isEmpty() && ("FAILED".equals(current.get("status"))
                    || "COMMIT_OUTCOME_UNKNOWN".equals(current.get("status")))) {
                // Only the exact transition's durable supervisor observation can fill the missing code.
                // It supplies neither a RESULT nor any counters, release proof or commit evidence.
                String dedupe = EtlNotifyOutbox.dedupeKey(id, EtlNotifyOutbox.RUN_TERMINAL, generation, hash);
                List<String> payloads = jdbc.queryForList("SELECT payload_json FROM t_etl_notify_outbox"
                                + " WHERE dedupe_key=? AND run_id=? AND execution_generation=? AND snapshot_hash=? AND event_type=?",
                        String.class, dedupe, id, generation, hash, EtlNotifyOutbox.RUN_TERMINAL);
                if (payloads.size() == 1) {
                    JsonNode payload = parse(payloads.get(0));
                    String code = payload.path("supervisorStopCode").textValue();
                    if (id.equals(payload.path("runId").textValue())
                            && current.get("status").equals(payload.path("status").textValue())
                            && EtlNotifyOutbox.validSupervisorStop(current.get("status"), code)) {
                        current.put("errorCode", code);
                    }
                }
            }
            Long rejected = null;
            if (EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText())) {
                EtlRejectArtifactContract.Plan plan = deriveRejectPlan(snapshot, id, generation, hash);
                List<ObjectNode> observations = rejectObservations(current, plan, true);
                if (!observations.isEmpty() && "CONFIRMED".equals(observations.get(0).path("status").asText())) {
                    rejected = observations.get(0).at("/artifact/rowCount").longValue();
                }
            } else if (!summaries.isEmpty() && EtlRunFacts.linearPlan(snapshot)) {
                // Non-artifact pipelines can still have measured zero rejects. Never use diagnostics
                // as a substitute for an absent, UNKNOWN or NOT_PUBLISHED rejection artifact.
                List<ObjectNode> diagnostics = jdbc.query("SELECT id,execution_generation,snapshot_hash,diagnostics_json"
                                + " FROM t_etl_run_diagnostics WHERE id=? AND execution_generation=? AND snapshot_hash=?",
                        (row, index) -> readNodeDiagnostics(current, row.getString("id"), row.getLong("execution_generation"),
                                row.getString("snapshot_hash"), row.getString("diagnostics_json"), snapshot), id, generation, hash);
                if (!diagnostics.isEmpty()) rejected = EtlRunFacts.diagnosticRejects(diagnostics.get(0));
            }
            ObjectNode summary = summaries.isEmpty() ? null : summaries.get(0);
            boolean verifiedCounters = summary != null && (!EtlSinkReceipts.supported(snapshot)
                    || new EtlSinkReceipts(current, snapshot, summary, sinkRows(id)).complete);
            return EtlRunFacts.project(current, summary, rejected, verifiedCounters);
        }));
    }

    /**
     * EXP-16C: durable UNKNOWN recovery link. PENDING and materialization share one transaction
     * with run creation; a failed materialization rolls back only its attempted new-run writes.
     */
    public Map<String, Object> supersede(long actorId, String runId, String versionId, JsonNode parameters,
                                         String relation, String idempotencyKey) {
        return supersede(actorId, runId, versionId, parameters, relation, idempotencyKey, () -> { });
    }

    public Map<String, Object> supersede(long actorId, String runId, String versionId, JsonNode parameters,
                                          String relation, String idempotencyKey, Runnable beforeMaterialize) {
        actor(actorId);
        if (beforeMaterialize == null) throw error("ETL_INVALID_ARGUMENT", 400);
        final String original = identifier(runId);
        final String requestedVersion = identifier(versionId);
        if (!"RECOVERY_RERUN".equals(relation)) throw error("ETL_RUN_LINK_CONFLICT", 422);
        final String key = text(idempotencyKey, 128, true);
        if (!identifierText(key, 128)) throw error("ETL_INVALID_ARGUMENT", 400);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(original, true);
            long generation = number(current, "executionGeneration");
            String snapshotHash = (String) current.get("snapshotHash");
            Map<String, Object> link = supersedeLink(original, generation);
            boolean unknown = "COMMIT_OUTCOME_UNKNOWN".equals(current.get("status"));
            boolean locked = !jdbc.queryForList("SELECT target_key FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?",
                    String.class, original, generation).isEmpty();
            if (!requestedVersion.equals(current.get("versionId"))) throw error("ETL_RUN_LINK_CONFLICT", 422);
            Map<String, Object> published = version((String) current.get("flowId"), requestedVersion, true);
            if (!Objects.equals(snapshotHash, published.get("snapshotHash"))) throw error("ETL_RUN_LINK_CONFLICT", 422);
            if (link == null && (!unknown || !locked)) throw error("ETL_RUN_LINK_CONFLICT", 409);

            ObjectNode resolved = EtlParameterContract.resolve(((JsonNode) published.get("snapshot")).get("definition"), parameters);
            ObjectNode request = json.createObjectNode().put("runId", original).put("generation", generation)
                    .put("snapshotHash", snapshotHash).put("versionId", requestedVersion).put("relation", relation);
            if (resolved == null) request.putNull("parameters"); else request.set("parameters", resolved);
            String requestHash = contentHash(request);
            String operation = "SUPERSEDE:" + original;
            String keyHash = sha256(key);
            String requestId = sha256(json.createArrayNode().add(actorId).add(operation).add(keyHash).toString());
            List<Map<String, Object>> requestRows = jdbc.query("SELECT request_hash FROM t_etl_request WHERE id=?",
                    (row, index) -> map("requestHash", row.getString(1)), requestId);
            boolean requestReplay = !requestRows.isEmpty();
            if (requestReplay && !requestHash.equals(requestRows.get(0).get("requestHash"))) {
                throw error("ETL_IDEMPOTENCY_CONFLICT", 409);
            }
            if (link != null && !requestReplay) throw error("ETL_RUN_LINK_CONFLICT", 409);
            if (link != null && (!requestHash.equals(link.get("requestHash"))
                    || !Objects.equals(snapshotHash, link.get("supersededSnapshotHash")))) {
                throw error("ETL_RUN_LINK_CONFLICT", 409);
            }
            if (link == null) {
                if (!unknown || !locked) throw error("ETL_RUN_LINK_CONFLICT", 409);
                String linkId = uuid();
                jdbc.update("INSERT INTO t_etl_run_link (id,superseded_run_id,superseded_generation,superseded_snapshot_hash,new_run_id,relation,status,request_hash,create_by,create_time) VALUES(?,?,?,?,NULL,?,?,?,?,?)",
                        linkId, original, generation, snapshotHash, relation, "PENDING", requestHash, actorId, now());
                link = supersedeLink(original, generation);
            }
            if ("MATERIALIZED".equals(link.get("status"))) {
                Map<String, Object> replay = new LinkedHashMap<>(link);
                Map<String, Object> materializedRun = run((String) link.get("newRunId"), false);
                replay.put("newRunStatus", materializedRun.get("status"));
                return replay;
            }
            if (!"PENDING".equals(link.get("status"))) throw error("ETL_STORE_UNAVAILABLE", 503);
            // The durable intent already owns this generation. Its lock may be gone after a
            // terminal settlement; materialization no longer depends on UNKNOWN status.
            if (unknown || locked) {
                if (!requestReplay) {
                    jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time) VALUES(?,?,?,?,?,?,?)",
                            requestId, actorId, operation, keyHash, requestHash, "{}", now());
                }
                Map<String, Object> pending = new LinkedHashMap<>(link);
                pending.put("status", "PENDING");
                return pending;
            }
            if (!("SUCCEEDED".equals(current.get("status")) || "FAILED".equals(current.get("status"))
                    || "CANCELLED".equals(current.get("status")))) throw error("ETL_RUN_LINK_CONFLICT", 409);

            try { beforeMaterialize.run(); }
            catch (EtlFlowException safeFailure) { throw safeFailure; }
            catch (RuntimeException unsafeFailure) { throw error("ETL_RUN_ADMISSION_FAILED", 503); }
            Snapshot snapshot = inspectSnapshot((JsonNode) published.get("snapshot"), "ETL_SNAPSHOT_CORRUPT", 503);
            Timestamp created = now();
            String newRunId = uuid();
            jdbc.update("INSERT INTO t_etl_run (id,flow_id,version_id,version_no,protocol_version,snapshot_hash,parameters_json,parameters_hash,status,execution_generation,create_by,create_time,update_time) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    newRunId, current.get("flowId"), requestedVersion, published.get("versionNo"), published.get("protocolVersion"), snapshotHash,
                    resolved == null ? null : resolved.toString(), resolved == null ? null : EtlParameterContract.hash(resolved),
                    "QUEUED", 1L, actorId, created, created);
            for (String target : snapshot.targets) {
                try {
                    jdbc.update("INSERT INTO t_etl_target_lock (id,target_key,run_id,execution_generation,create_time) VALUES(?,?,?,?,?)",
                            target, target, newRunId, 1L, created);
                } catch (DuplicateKeyException busy) {
                    throw error("ETL_TARGET_BUSY", 409);
                }
            }
            requireCheckpointSettled(published);
            for (Map.Entry<String, String> node : snapshot.nodes.entrySet()) {
                jdbc.update("INSERT INTO t_etl_step_run (id,run_id,node_id,node_kind,status,execution_generation,create_time,update_time) VALUES(?,?,?,?,?,?,?,?)",
                        uuid(), newRunId, node.getKey(), node.getValue(), "QUEUED", 1L, created, created);
            }
            if (jdbc.update("UPDATE t_etl_run_link SET new_run_id=?,status='MATERIALIZED' WHERE id=? AND status='PENDING' AND request_hash=?",
                    newRunId, link.get("id"), requestHash) != 1) throw error("ETL_RUN_LINK_CONFLICT", 409);
            Map<String, Object> result = new LinkedHashMap<>(link);
            result.put("newRunId", newRunId);
            result.put("status", "MATERIALIZED");
            result.put("createTime", created);
            return result;
        }));
    }

    private Map<String, Object> supersedeLink(String original, long generation) {
        List<Map<String, Object>> rows = jdbc.query("SELECT id,superseded_run_id,superseded_generation,superseded_snapshot_hash,new_run_id,relation,status,request_hash,create_by,create_time FROM t_etl_run_link WHERE superseded_run_id=? AND superseded_generation=?",
                (row, index) -> map("id", row.getString("id"), "supersededRunId", row.getString("superseded_run_id"),
                        "supersededGeneration", row.getLong("superseded_generation"), "supersededSnapshotHash", row.getString("superseded_snapshot_hash"),
                        "newRunId", row.getString("new_run_id"), "relation", row.getString("relation"), "status", row.getString("status"),
                        "requestHash", row.getString("request_hash"), "createBy", row.getLong("create_by"), "createTime", row.getTimestamp("create_time")), original, generation);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Independent artifact read only: authenticate before loading private observations and before
     * any file I/O. A repeatable-read transaction keeps run/version/role facts on one snapshot.
     * No summary or diagnostics parser participates, and no confirmation/repair is performed.
     */
    RejectArtifactReadContext rejectArtifactReadContext(String runId, long actorId, String role) {
        if (actorId < 1 || !("ADMIN".equals(role) || "DBA".equals(role))) {
            throw error("ETL_ARTIFACT_FORBIDDEN", 403);
        }
        final String id = identifier(runId);
        TransactionTemplate reads = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return safely(() -> reads.execute(transaction -> {
            Map<String, Object> current = run(id, false);
            if (!("ADMIN".equals(role) || number(current, "createBy") == actorId)) {
                throw error("ETL_ARTIFACT_FORBIDDEN", 403);
            }
            long generation = number(current, "executionGeneration");
            Object hashValue = current.get("snapshotHash");
            if (generation < 1 || !(hashValue instanceof String)
                    || !((String) hashValue).matches("[0-9a-f]{64}")) {
                throw error("ETL_SNAPSHOT_CORRUPT", 503);
            }
            String hash = (String) hashValue;
            JsonNode snapshot = owningSnapshot(current, hash);
            if (!EtlRejectSnapshotContract.supports(snapshot.path("capabilityVersion").asText())) {
                // Old/non-selected runs have no role. An unexpected persisted role is corruption,
                // not permission to derive a caller-defined Plan or synthesize NOT_PUBLISHED.
                Long count = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Long.class, id);
                if (count == null || count != 0L) throw error("ETL_REJECT_ARTIFACT_CORRUPT", 503);
                return new RejectArtifactReadContext(null, null);
            }
            EtlRejectArtifactContract.Plan plan = deriveRejectPlan(snapshot, id, generation, hash);
            List<ObjectNode> observations = rejectObservations(current, plan);
            return new RejectArtifactReadContext(plan, observations.isEmpty() ? null : observations.get(0));
        }));
    }

    /** Only this store can mint an authenticated owning context; the Plan is immutable. */
    static final class RejectArtifactReadContext {
        private final EtlRejectArtifactContract.Plan plan;
        private final ObjectNode observation;

        private RejectArtifactReadContext(EtlRejectArtifactContract.Plan plan, ObjectNode observation) {
            this.plan = plan;
            this.observation = observation == null ? null : observation.deepCopy();
        }

        EtlRejectArtifactContract.Plan plan() { return plan; }
        ObjectNode observation() { return observation == null ? null : observation.deepCopy(); }
    }

    /** Owning persisted bytes and version identity establish trust; a caller-supplied Plan cannot. */
    EtlRejectArtifactContract.Plan rejectPlan(String runId, long expectedGeneration, String expectedSnapshotHash) {
        final String id = identifier(runId);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (expectedGeneration < 1 || number(current, "executionGeneration") != expectedGeneration
                    || !Objects.equals(expectedSnapshotHash, current.get("snapshotHash"))) throw error("ETL_STATE_CONFLICT", 409);
            return deriveRejectPlan(owningSnapshot(current, expectedSnapshotHash), id, expectedGeneration, expectedSnapshotHash);
        }));
    }

    // Published versions are immutable in the application. Read their original bytes once,
    // after the parent run lock, and keep this context in the caller's result transaction.
    private JsonNode owningSnapshot(Map<String, Object> current, String hash) {
        Map<String, Object> published = version((String) current.get("flowId"), (String) current.get("versionId"), true);
        if (!hash.equals(published.get("snapshotHash"))
                || number(current, "versionNo") != number(published, "versionNo")
                || number(current, "protocolVersion") != number(published, "protocolVersion")) {
            throw error("ETL_SNAPSHOT_CORRUPT", 503);
        }
        return (JsonNode) published.get("snapshot");
    }

    private static EtlRejectArtifactContract.Plan deriveRejectPlan(JsonNode snapshot, String id, long generation, String hash) {
        try { return EtlRejectSnapshotContract.derive(snapshot, id, generation, hash); }
        catch (EtlGraphContract.ContractException unsafe) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
    }

    /** Non-activated role permit. The typed value cannot be deserialized from a worker frame. */
    RejectPermit permitRejectPublication(String runId, long generation, String hash, String nonce, long sequence,
                                          JsonNode candidate, EtlRejectArtifactStore artifacts,
                                          EtlAdmissionGuard admission, RuntimeExecutionGate gate) {
        final String id = identifier(runId);
        if (generation < 1 || hash == null || !hash.matches("[0-9a-f]{64}")
                || nonce == null || !nonce.matches("[0-9a-f]{64}") || sequence < 1
                || artifacts == null || admission == null || gate == null) throw error("ETL_STATE_CONFLICT", 409);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            rejectFence(current, generation, hash, false);
            JsonNode snapshot = owningSnapshot(current, hash);
            EtlRejectArtifactContract.Plan plan = deriveRejectPlan(snapshot, id, generation, hash);
            validateStepsAndLocks(id, current, inspectSnapshot(snapshot, "ETL_SNAPSHOT_CORRUPT", 503), "RUNNING", generation);
            if (!rejectObservations(current, plan).isEmpty()) throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
            final ObjectNode descriptor;
            try { descriptor = EtlRejectArtifactContract.descriptor(candidate, plan); }
            catch (EtlGraphContract.ContractException invalid) { throw error("ETL_INVALID_REJECT_ARTIFACT", 422); }
            admission.checkWorkerMayWrite();
            gate.assertReady();
            EtlRejectArtifactStore.Authority authority = artifacts.authorize(plan, descriptor);
            gate.assertReady();
            return new RejectPermit(this, artifacts, authority, id, generation, hash, nonce, sequence,
                    plan.storageBindingHash(), descriptor);
        }));
    }

    /**
     * The run row lock spans physical sidecar durability, first observation INSERT and commit.
     * A racing terminal transition cannot release the shared root reservation during this gap.
     * A later SQL failure leaves durable files intact and causes no confirmation ACK.
     */
    ObjectNode confirmRejectPublication(RejectPermit permit, String nonce, long permitSequence) {
        if (permit == null || permit.owner != this || !permit.nonce.equals(nonce)
                || permit.sequence != permitSequence) throw error("ETL_STATE_CONFLICT", 409);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(permit.runId, true);
            rejectFence(current, permit.generation, permit.snapshotHash, true);
            JsonNode snapshot = owningSnapshot(current, permit.snapshotHash);
            EtlRejectArtifactContract.Plan plan = deriveRejectPlan(snapshot, permit.runId, permit.generation, permit.snapshotHash);
            if (!plan.storageBindingHash().equals(permit.planHash)) throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
            String phase = (String) current.get("status");
            validateStepsAndLocks(permit.runId, current, inspectSnapshot(snapshot, "ETL_SNAPSHOT_CORRUPT", 503), phase, permit.generation);
            ObjectNode candidate = EtlRejectArtifactContract.descriptor(permit.candidate, plan);
            List<ObjectNode> previous = rejectObservations(current, plan);
            ObjectNode observation = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("status", "CONFIRMED");
            observation.set("artifact", candidate);
            observation = normalizeReject(observation, plan);
            if (!previous.isEmpty() && !sameRejectValue(previous.get(0), observation)) {
                throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
            }
            // The fixed verifier is not a caller-supplied boolean, receipt, Plan or callback.
            ObjectNode verified = permit.artifacts.confirm(permit.authority, plan, candidate);
            if (!sameRejectValue(candidate, verified)) throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
            if (previous.isEmpty() && jdbc.update(
                    "INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES(?,?,?,?,?,?)",
                    permit.runId, permit.generation, permit.snapshotHash, plan.storageBindingHash(), observation.toString(), now()) != 1) {
                throw error("ETL_STORE_UNAVAILABLE", 503);
            }
            return observation;
        }));
    }

    private static void rejectFence(Map<String, Object> current, long generation, String hash, boolean existingPermit) {
        String phase = (String) current.get("status");
        if (number(current, "executionGeneration") != generation || !hash.equals(current.get("snapshotHash"))
                || !("RUNNING".equals(phase) || existingPermit && "CANCEL_REQUESTED".equals(phase))) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
    }

    static final class RejectPermit {
        private final EtlFlowStore owner;
        private final EtlRejectArtifactStore artifacts;
        private final EtlRejectArtifactStore.Authority authority;
        private final String runId, snapshotHash, nonce, planHash;
        private final long generation, sequence;
        private final ObjectNode candidate;
        private RejectPermit(EtlFlowStore owner, EtlRejectArtifactStore artifacts, EtlRejectArtifactStore.Authority authority,
                             String runId, long generation, String snapshotHash, String nonce, long sequence,
                             String planHash, ObjectNode candidate) {
            this.owner = owner; this.artifacts = artifacts; this.authority = authority;
            this.runId = runId; this.generation = generation; this.snapshotHash = snapshotHash;
            this.nonce = nonce; this.sequence = sequence; this.planHash = planHash; this.candidate = candidate.deepCopy();
        }
    }

    /** Public detail only. A damaged observation must not break internal run coordination. */
    public Map<String, Object> getRunDetails(String runId) {
        final String id = identifier(runId);
        // A concurrent RESULT completes the summary and all sink counters atomically. At REPEATABLE_READ
        // H2 pins each table on first access, so count this run's sinks in the header statement as well.
        // A scalar subquery avoids duplicating the large snapshot and diagnostics once per sink.
        TransactionTemplate reads = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return safely(() -> reads.execute(transaction -> {
            List<Map<String, Object>> rows = jdbc.query("SELECT r." + RUN_COLUMNS.replace(",", ",r.")
                    + ",s.id AS result_id,s.execution_generation AS result_generation,s.snapshot_hash AS result_hash,s.summary_json AS result_json"
                    + ",d.id AS diagnostics_id,d.execution_generation AS diagnostics_generation,d.snapshot_hash AS diagnostics_hash,d.diagnostics_json"
                    + ",v.snapshot_json AS diagnostics_snapshot,v.snapshot_hash AS diagnostics_snapshot_hash"
                    + ",v.version_no AS diagnostics_version_no,v.protocol_version AS diagnostics_protocol_version"
                    + ",(SELECT COUNT(*) FROM t_etl_run_sink_result sr WHERE sr.run_id=r.id) AS receipt_count"
                    + " FROM t_etl_run r LEFT JOIN t_etl_run_result s ON s.id=r.id"
                    + " LEFT JOIN t_etl_run_diagnostics d ON d.id=r.id"
                    + " LEFT JOIN t_etl_flow_version v ON v.id=r.version_id AND v.flow_id=r.flow_id WHERE r.id=?", (row, index) -> {
                Map<String, Object> result = exposeParameters(RUN_ROW.mapRow(row, index));
                String resultId = row.getString("result_id");
                result.put("resultSummary", resultId == null ? JsonNodeFactory.instance.nullNode()
                        : readResultSummary(result, resultId, row.getLong("result_generation"),
                                row.getString("result_hash"), row.getString("result_json")));
                String diagnosticsId = row.getString("diagnostics_id");
                JsonNode snapshot = detailSnapshot(result, row.getString("diagnostics_snapshot"),
                        row.getString("diagnostics_snapshot_hash"), row.getLong("diagnostics_version_no"),
                        row.getInt("diagnostics_protocol_version"), diagnosticsId != null);
                result.put("nodeDiagnostics", diagnosticsId == null ? JsonNodeFactory.instance.nullNode()
                        : readNodeDiagnostics(result, diagnosticsId, row.getLong("diagnostics_generation"),
                                row.getString("diagnostics_hash"), row.getString("diagnostics_json"), snapshot));
                if (snapshot != null && EtlSinkReceipts.supported(snapshot)) {
                    long count = row.getLong("receipt_count");
                    List<Map<String, Object>> sinks = count > 0 && count <= EtlRouteOutboundContract.MAX_V7_SINKS
                            ? sinkRows(id) : Collections.emptyList();
                    result.put("sinkReceipts", new EtlSinkReceipts(result, snapshot,
                            (JsonNode) result.get("resultSummary"), count == sinks.size() ? sinks : Collections.emptyList()).receipts);
                }
                return result;
            }, id);
            if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
            Map<String, Object> result = rows.get(0);
            result.put("steps", jdbc.query("SELECT " + STEP_COLUMNS + " FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", STEP_ROW, id));
            List<Map<String, Object>> preparation = tablePreparation(result);
            if (!preparation.isEmpty()) result.put("tablePreparation", preparation);
            if ("SUCCEEDED".equals(result.get("status")) && pendingCheckpoint(result)) {
                result.put("checkpointPending", true);
            }
            return result;
        }));
    }

    /** Trusted supervisor observation, not commit evidence, a retry, or an unlock operation. */
    public void recordResultSummary(String runId, long expectedGeneration, String expectedSnapshotHash, JsonNode summary) {
        recordResultObservation(runId, expectedGeneration, expectedSnapshotHash, summary, null);
    }

    /** Both observations commit atomically before a negotiated RESULT may be acknowledged. */
    public void recordResultObservation(String runId, long expectedGeneration, String expectedSnapshotHash,
                                        JsonNode summary, JsonNode diagnostics) {
        recordResultObservations(runId, expectedGeneration, expectedSnapshotHash, summary, diagnostics, null, null, false, null);
    }

    /**
     * EXP-11D: the v6 RESULT transaction also completes the per-sink observations. Nothing is
     * acknowledged before the summary, the diagnostics and every sink row are durable together.
     */
    public void recordMultiSinkResultObservation(String runId, long expectedGeneration, String expectedSnapshotHash,
                                                 JsonNode summary, JsonNode diagnostics, JsonNode sinks) {
        recordResultObservations(runId, expectedGeneration, expectedSnapshotHash, summary, diagnostics, null, null, false, sinks);
    }

    /**
     * EXP-11D: one sink's AFTER_COMMIT. COMMITTED/NONE/COMMITTED with NULL counters, because the
     * counters only exist in the RESULT frame; the insert is the durable commit fact itself.
     */
    public void recordSinkCommit(String runId, long expectedGeneration, String expectedSnapshotHash,
                                 String sinkNodeId, int commitOrder) {
        final String id = identifier(runId);
        if (expectedGeneration < 1L || expectedSnapshotHash == null || !expectedSnapshotHash.matches("[0-9a-fA-F]{64}")
                || sinkNodeId == null || !identifierText(sinkNodeId, 128)
                || commitOrder < 1 || commitOrder > EtlRouteOutboundContract.MAX_V7_SINKS) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String hash = expectedSnapshotHash.toLowerCase(Locale.ROOT);
        safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != expectedGeneration || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            if (!"COMMITTING".equals(current.get("status"))) { throw error("ETL_STATE_CONFLICT", 409); }
            Snapshot snapshot = inspectSnapshot(owningSnapshot(current, hash), "ETL_SNAPSHOT_CORRUPT", 503);
            String target = snapshot.sinkTargets.get(sinkNodeId);
            if (target == null) { throw error("ETL_STATE_CONFLICT", 409); }
            // The commit order is the frozen ascending sink order, never a caller-chosen position.
            if (!new ArrayList<>(snapshot.sinkTargets.keySet()).get(commitOrder - 1).equals(sinkNodeId)) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            List<Map<String, Object>> rows = sinkRows(id);
            if (rows.size() != commitOrder - 1) { throw error("ETL_STATE_CONFLICT", 409); }
            for (int index = 0; index < rows.size(); index++) {
                Map<String, Object> row = rows.get(index);
                if (number(row, "commitOrder") != index + 1L || !"COMMITTED".equals(row.get("status"))
                        || !"COMMITTED".equals(row.get("targetState")) || !"NONE".equals(row.get("code"))
                        || !snapshot.targets.contains(row.get("targetKey"))
                        || number(row, "generation") != expectedGeneration || !hash.equals(row.get("snapshotHash"))) {
                    throw error("ETL_STATE_CONFLICT", 409);
                }
                if (sinkNodeId.equals(row.get("nodeId"))) { throw error("ETL_STATE_CONFLICT", 409); }
            }
            Timestamp now = now();
            if (jdbc.update("INSERT INTO t_etl_run_sink_result (id,run_id,node_id,execution_generation,snapshot_hash,"
                                    + "target_key,commit_order,status,code,target_state,create_time,update_time)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    uuid(), id, sinkNodeId, expectedGeneration, hash, target, commitOrder,
                    "COMMITTED", "NONE", "COMMITTED", now, now) != 1) {
                throw error("ETL_STORE_UNAVAILABLE", 503);
            }
            return null;
        }));
    }

    void recordResultObservation(String runId, long expectedGeneration, String expectedSnapshotHash,
                                 JsonNode summary, JsonNode diagnostics, JsonNode rejectObservation) {
        if (diagnostics == null) { throw error("ETL_INVALID_NODE_DIAGNOSTICS", 422); }
        if (rejectObservation == null) { throw error("ETL_INVALID_REJECT_ARTIFACT", 422); }
        recordResultObservations(runId, expectedGeneration, expectedSnapshotHash, summary, diagnostics,
                null, rejectObservation, true, null);
    }

    /**
     * Non-activated, supervisor-only prerequisite for three atomic observations. The caller owns
     * trusted Plan derivation: matching run/generation/hash alone does NOT prove snapshot plan,
     * schema or budget provenance. No current worker session calls this overload. This seam can
     * never create CONFIRMED; a later server file verifier/permit must establish that fact first.
     */
    void recordResultObservation(String runId, long expectedGeneration, String expectedSnapshotHash,
                                 JsonNode summary, JsonNode diagnostics, EtlRejectArtifactContract.Plan rejectPlan,
                                 JsonNode rejectObservation) {
        if (rejectPlan == null || rejectObservation == null) { throw error("ETL_INVALID_REJECT_ARTIFACT", 422); }
        recordResultObservations(runId, expectedGeneration, expectedSnapshotHash, summary, diagnostics,
                rejectPlan, rejectObservation, false, null);
    }

    private void recordResultObservations(String runId, long expectedGeneration, String expectedSnapshotHash,
                                          JsonNode summary, JsonNode diagnostics, EtlRejectArtifactContract.Plan rejectPlan,
                                          JsonNode rejectObservation, boolean deriveOwningReject, JsonNode sinks) {
        final String id = identifier(runId);
        if (expectedGeneration <= 0L || expectedSnapshotHash == null || !expectedSnapshotHash.matches("[0-9a-fA-F]{64}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String hash = expectedSnapshotHash.toLowerCase(Locale.ROOT);
        final ObjectNode normalized = EtlResultSummary.normalize(summary);
        final String encoded = normalized.toString();
        final ObjectNode callerReject = rejectPlan == null ? null : normalizeReject(rejectObservation, rejectPlan);
        if (rejectPlan != null) { validateRejectPlanFence(rejectPlan, id, expectedGeneration, hash); }
        safely(() -> transaction(() -> {
            // Parent row locking serializes first inserts and atomically fences execution identity.
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != expectedGeneration || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            String state = (String) current.get("status");
            boolean partial = "PARTIALLY_COMMITTED".equals(state);
            if (!("SUCCEEDED".equals(state) || "FAILED".equals(state) || "CANCELLED".equals(state)
                    || "COMMIT_OUTCOME_UNKNOWN".equals(state) || partial)) { throw error("ETL_STATE_CONFLICT", 409); }
            JsonNode snapshot = owningSnapshot(current, hash);
            EtlRejectArtifactContract.Plan effectiveRejectPlan = deriveOwningReject
                    ? deriveRejectPlan(snapshot, id, expectedGeneration, hash) : rejectPlan;
            ObjectNode normalizedReject = deriveOwningReject ? normalizeReject(rejectObservation, effectiveRejectPlan) : callerReject;
            ObjectNode normalizedDiagnostics = diagnostics == null ? null : EtlNodeDiagnostics.normalize(diagnostics, snapshot);
            List<ObjectNode> existing = jdbc.query("SELECT id,execution_generation,snapshot_hash,summary_json FROM t_etl_run_result WHERE id=?",
                    (row, index) -> readResultSummary(current, row.getString("id"), row.getLong("execution_generation"),
                            row.getString("snapshot_hash"), row.getString("summary_json")), id);
            if (!existing.isEmpty()) {
                if (!normalized.equals(existing.get(0))) {
                    // EXP-11D: a partially committed run keeps its first durable observation; any
                    // rewrite of the settlement or summary is unresolved rather than silent.
                    throw error(partial ? "ETL_PARTIAL_COMMIT_UNRESOLVED" : "ETL_RESULT_SUMMARY_CONFLICT", 409);
                }
            } else {
                if (jdbc.update("INSERT INTO t_etl_run_result (id,execution_generation,snapshot_hash,summary_json,create_time) VALUES(?,?,?,?,?)",
                        id, expectedGeneration, hash, encoded, now()) != 1) { throw error("ETL_STORE_UNAVAILABLE", 503); }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("runId", id);
                payload.put("status", normalized.get("status").textValue());
                EtlNotifyOutbox.enqueue(jdbc, json, id, expectedGeneration, hash,
                        EtlNotifyOutbox.RUN_RESULT_RECORDED, payload, now(), alertsEnabled);
            }
            if (normalizedDiagnostics != null) {
                List<ObjectNode> previous = jdbc.query("SELECT id,execution_generation,snapshot_hash,diagnostics_json FROM t_etl_run_diagnostics WHERE id=?",
                        (row, index) -> readNodeDiagnostics(current, row.getString("id"), row.getLong("execution_generation"),
                                row.getString("snapshot_hash"), row.getString("diagnostics_json"), snapshot), id);
                if (!previous.isEmpty()) {
                    if (!normalizedDiagnostics.equals(previous.get(0))) { throw error("ETL_NODE_DIAGNOSTICS_CONFLICT", 409); }
                } else if (jdbc.update("INSERT INTO t_etl_run_diagnostics (id,execution_generation,snapshot_hash,diagnostics_json,create_time) VALUES(?,?,?,?,?)",
                        id, expectedGeneration, hash, normalizedDiagnostics.toString(), now()) != 1) {
                    throw error("ETL_STORE_UNAVAILABLE", 503);
                }
            }
            if (normalizedReject != null) {
                List<ObjectNode> previous = rejectObservations(current, effectiveRejectPlan);
                if (!previous.isEmpty()) {
                    ObjectNode existingReject = previous.get(0);
                    // A lost worker ACK may report UNKNOWN after an already durable server confirmation.
                    // Never replace that fact; a different descriptor or NOT_PUBLISHED is a conflict.
                    boolean preserveConfirmed = "CONFIRMED".equals(existingReject.path("status").textValue())
                            && "UNKNOWN".equals(normalizedReject.path("status").textValue())
                            && (normalizedReject.get("artifact").isNull()
                            || sameRejectValue(normalizedReject.get("artifact"), existingReject.get("artifact")));
                    if (!sameRejectValue(normalizedReject, existingReject) && !preserveConfirmed) {
                        throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
                    }
                } else {
                    if ("CONFIRMED".equals(normalizedReject.path("status").textValue())) {
                        throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409);
                    }
                    if (jdbc.update("INSERT INTO t_etl_run_reject (id,execution_generation,snapshot_hash,plan_hash,observation_json,create_time) VALUES(?,?,?,?,?,?)",
                            id, expectedGeneration, hash, effectiveRejectPlan.storageBindingHash(), normalizedReject.toString(), now()) != 1) {
                        throw error("ETL_STORE_UNAVAILABLE", 503);
                    }
                }
            }
            if (sinks != null) completeSinkObservations(id, expectedGeneration, hash, snapshot, sinks);
            return null;
        }));
    }

    /**
     * EXP-11D: fill in the counters and the raw sink JSON of already declared sink rows, or insert
     * the rows of sinks that never started. A differing status/target or a second, different
     * completion is a conflict; the same value written twice stays idempotent.
     */
    private void completeSinkObservations(String runId, long generation, String hash, JsonNode snapshot, JsonNode sinks) {
        boolean v7 = EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(snapshot.path("capabilityVersion").asText());
        int minSinks = v7 ? 1 : 2;
        int maxSinks = v7 ? EtlRouteOutboundContract.MAX_V7_SINKS : EtlDagContract.MAX_SINKS;
        if (!sinks.isArray() || sinks.size() < minSinks || sinks.size() > maxSinks) {
            throw error("ETL_WORKER_PROTOCOL_FAILED", 422);
        }
        Map<String, String> targets = inspectSnapshot(snapshot, "ETL_SNAPSHOT_CORRUPT", 503).sinkTargets;
        Map<String, Map<String, Object>> existing = new LinkedHashMap<>();
        List<Map<String, Object>> rows = sinkRows(runId);
        if (rows.size() > sinks.size()) { throw error("ETL_SINK_RESULT_CONFLICT", 409); }
        for (Map<String, Object> row : rows) {
            if (number(row, "generation") != generation || !hash.equals(row.get("snapshotHash"))
                    || existing.put((String) row.get("nodeId"), row) != null) {
                throw error("ETL_SINK_RESULT_CONFLICT", 409);
            }
        }
        int index = 0;
        for (JsonNode sink : sinks) {
            String nodeId = EtlGraphContract.identifier(sink, "nodeId", false);
            String status = EtlGraphContract.text(sink, "status", 32, false);
            String code = EtlGraphContract.text(sink, "code", 64, false);
            String targetState = EtlGraphContract.text(sink, "targetState", 32, false);
            String rowStatus = "SUCCEEDED".equals(status) ? "COMMITTED" : status;
            long readRows = EtlGraphContract.integer(sink, "readRows", 0, Long.MAX_VALUE);
            long batchedRows = EtlGraphContract.integer(sink, "batchedRows", 0, Long.MAX_VALUE);
            long valueBytes = EtlGraphContract.integer(sink, "valueBytes", 0, Long.MAX_VALUE);
            long elapsedMillis = EtlGraphContract.integer(sink, "elapsedMillis", 0, Long.MAX_VALUE);
            String target = targets.get(nodeId);
            if (target == null) { throw error("ETL_SINK_RESULT_CONFLICT", 409); }
            String encoded = EtlGraphContract.canonical(sink).toString();
            Map<String, Object> row = existing.get(nodeId);
            Timestamp now = now();
            if (row == null) {
                if (jdbc.update("INSERT INTO t_etl_run_sink_result (id,run_id,node_id,execution_generation,snapshot_hash,"
                                        + "target_key,commit_order,status,code,target_state,read_rows,batched_rows,"
                                        + "value_bytes,elapsed_millis,sink_json,create_time,update_time)"
                                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        uuid(), runId, nodeId, generation, hash, target, ++index, rowStatus, code, targetState,
                        readRows, batchedRows, valueBytes, elapsedMillis, encoded, now, now) != 1) {
                    throw error("ETL_STORE_UNAVAILABLE", 503);
                }
                continue;
            }
            if (!rowStatus.equals(row.get("status")) || !targetState.equals(row.get("targetState"))
                    || !target.equals(row.get("targetKey"))) { throw error("ETL_SINK_RESULT_CONFLICT", 409); }
            if (row.get("readRows") == null) {
                if (jdbc.update("UPDATE t_etl_run_sink_result SET read_rows=?,batched_rows=?,value_bytes=?,elapsed_millis=?,"
                                + "sink_json=?,update_time=? WHERE id=? AND read_rows IS NULL",
                        readRows, batchedRows, valueBytes, elapsedMillis, encoded, now, row.get("id")) != 1) {
                    throw error("ETL_SINK_RESULT_CONFLICT", 409);
                }
            } else if (number(row, "readRows") != readRows || number(row, "batchedRows") != batchedRows
                    || number(row, "valueBytes") != valueBytes
                    || !encoded.equals(EtlGraphContract.canonical(parse((String) row.get("sinkJson"))).toString())) {
                throw error("ETL_SINK_RESULT_CONFLICT", 409);
            }
            index++;
        }
    }

    /** Caller-free internal read. A normal transaction permits FOR UPDATE on PostgreSQL. */
    ObjectNode getRejectArtifactObservation(String runId, long expectedGeneration, String expectedSnapshotHash) {
        final String id = identifier(runId);
        if (expectedGeneration < 1 || expectedSnapshotHash == null || !expectedSnapshotHash.matches("[0-9a-fA-F]{64}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String hash = expectedSnapshotHash.toLowerCase(Locale.ROOT);
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != expectedGeneration || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            EtlRejectArtifactContract.Plan plan = deriveRejectPlan(owningSnapshot(current, hash), id, expectedGeneration, hash);
            List<ObjectNode> observations = rejectObservations(current, plan);
            return observations.isEmpty() ? null : observations.get(0);
        }));
    }

    /** Internal read only; no HTTP/detail field, file confirmation, recovery write or download permission. */
    ObjectNode getRejectArtifactObservation(String runId, long expectedGeneration, String expectedSnapshotHash,
                                            EtlRejectArtifactContract.Plan plan) {
        final String id = identifier(runId);
        if (expectedGeneration < 1 || expectedSnapshotHash == null || !expectedSnapshotHash.matches("[0-9a-fA-F]{64}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String hash = expectedSnapshotHash.toLowerCase(Locale.ROOT);
        validateRejectPlanFence(plan, id, expectedGeneration, hash);
        return safely(() -> readOnlyTransaction(() -> {
            Map<String, Object> current = run(id, false);
            if (number(current, "executionGeneration") != expectedGeneration || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            List<ObjectNode> observations = rejectObservations(current, plan);
            return observations.isEmpty() ? null : observations.get(0);
        }));
    }

    private List<ObjectNode> rejectObservations(Map<String, Object> current, EtlRejectArtifactContract.Plan plan) {
        return rejectObservations(current, plan, false);
    }

    private List<ObjectNode> rejectObservations(Map<String, Object> current, EtlRejectArtifactContract.Plan plan,
                                                 boolean currentGenerationOnly) {
        String sql = "SELECT id,execution_generation,snapshot_hash,plan_hash,observation_json FROM t_etl_run_reject WHERE id=?";
        Object[] args = {current.get("id")};
        if (currentGenerationOnly) {
            sql += " AND execution_generation=? AND snapshot_hash=?";
            args = new Object[]{current.get("id"), current.get("executionGeneration"), current.get("snapshotHash")};
        }
        return jdbc.query(sql,
                (row, index) -> {
                    String planHash = row.getString("plan_hash");
                    if (!Objects.equals(current.get("id"), row.getString("id"))
                            || number(current, "executionGeneration") != row.getLong("execution_generation")
                            || !Objects.equals(current.get("snapshotHash"), row.getString("snapshot_hash"))
                            || planHash == null || !planHash.matches("[0-9a-f]{64}")) {
                        throw error("ETL_REJECT_ARTIFACT_CORRUPT", 503);
                    }
                    if (!plan.storageBindingHash().equals(planHash)) { throw error("ETL_REJECT_ARTIFACT_CONFLICT", 409); }
                    String encoded = row.getString("observation_json");
                    if (encoded == null || encoded.length() > EtlRejectArtifactContract.MAX_BYTES) {
                        throw error("ETL_REJECT_ARTIFACT_CORRUPT", 503);
                    }
                    try { return EtlRejectArtifactContract.read(encoded.getBytes(StandardCharsets.UTF_8), plan); }
                    catch (EtlGraphContract.ContractException unsafe) { throw error("ETL_REJECT_ARTIFACT_CORRUPT", 503); }
                }, args);
    }

    private static ObjectNode normalizeReject(JsonNode observation, EtlRejectArtifactContract.Plan plan) {
        try { return EtlRejectArtifactContract.normalize(observation, plan); }
        catch (EtlGraphContract.ContractException unsafe) { throw error("ETL_INVALID_REJECT_ARTIFACT", 422); }
    }

    private static boolean sameRejectValue(JsonNode left, JsonNode right) {
        // Both inputs have passed the strict integral contract. JSON persistence may change
        // IntNode/LongNode/BigIntegerNode while retaining the same integer and field values.
        return EtlGraphContract.canonical(left).toString().equals(EtlGraphContract.canonical(right).toString());
    }

    private static void validateRejectPlanFence(EtlRejectArtifactContract.Plan plan, String id, long generation, String hash) {
        if (plan == null) { throw error("ETL_INVALID_REJECT_ARTIFACT", 422); }
        ObjectNode identity = plan.identity();
        if (!id.equals(identity.path("runId").textValue()) || generation != identity.path("generation").longValue()
                || !hash.equals(identity.path("snapshotHash").textValue())) { throw error("ETL_STATE_CONFLICT", 409); }
    }

    private static ObjectNode readResultSummary(Map<String, Object> run, String resultId, long generation, String hash, String encoded) {
        if (!Objects.equals(run.get("id"), resultId) || generation <= 0L
                || number(run, "executionGeneration") != generation || !Objects.equals(run.get("snapshotHash"), hash)) {
            throw error("ETL_RESULT_SUMMARY_CORRUPT", 503);
        }
        return EtlResultSummary.read(encoded);
    }

    private JsonNode detailSnapshot(Map<String, Object> run, String encoded, String hash, long versionNo,
                                    int protocolVersion, boolean diagnostics) {
        if (!diagnostics && number(run, "protocolVersion") != EtlChainContract.PROTOCOL_VERSION) return null;
        String code = diagnostics ? "ETL_NODE_DIAGNOSTICS_CORRUPT" : "ETL_SNAPSHOT_CORRUPT";
        if (encoded == null || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES
                || !Objects.equals(run.get("snapshotHash"), hash) || !Objects.equals(hash, sha256(encoded))
                || number(run, "versionNo") != versionNo || number(run, "protocolVersion") != protocolVersion) {
            throw error(code, 503);
        }
        JsonNode snapshot = parse(encoded);
        if (!diagnostics && !EtlSinkReceipts.supported(snapshot)) return null;
        inspectSnapshot(snapshot, code, 503, EtlDagContract.Validation.HISTORY_READ);
        if (snapshot.path("protocolVersion").intValue() != protocolVersion) { throw error(code, 503); }
        return snapshot;
    }

    private static ObjectNode readNodeDiagnostics(Map<String, Object> run, String id, long generation, String hash,
                                                   String encoded, JsonNode snapshot) {
        if (!Objects.equals(run.get("id"), id) || generation <= 0L
                || number(run, "executionGeneration") != generation || !Objects.equals(run.get("snapshotHash"), hash)) {
            throw error("ETL_NODE_DIAGNOSTICS_CORRUPT", 503);
        }
        return EtlNodeDiagnostics.read(encoded, snapshot);
    }

    /** Startup supervision only: never starts, claims, retries, repairs or unlocks any run. */
    public List<Map<String, Object>> listUnfinishedRuns(int limit) {
        if (limit < 1 || limit > 100) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return safely(() -> readOnlyTransaction(() -> {
            List<Map<String, Object>> rows = jdbc.query("SELECT " + RUN_COLUMNS + " FROM t_etl_run WHERE status IN ('QUEUED','STARTING','RUNNING','COMMITTING','CANCEL_REQUESTED') ORDER BY id ASC LIMIT ?",
                    (row, index) -> exposeParameters(RUN_ROW.mapRow(row, index)), limit);
            for (Map<String, Object> row : rows) {
                row.put("steps", jdbc.query("SELECT " + STEP_COLUMNS + " FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", STEP_ROW, row.get("id")));
            }
            return rows;
        }));
    }

    /** A read-only ownership check, not a claim or a permission to bypass caller-side cancellation. */
    public Map<String, Object> checkExecutionLease(String runId, long expectedGeneration, String expectedSnapshotHash) {
        return checkLease(runId, expectedGeneration, expectedSnapshotHash, false);
    }

    /** DDL requests are independent of Worker data commits. A durable intent without a verified
     * completion is always displayed as UNCERTAIN, including after process recovery. */
    void recordTablePreparation(String runId, long generation, String hash, String nodeId, String state) {
        final String id = identifier(runId);
        if (!Arrays.asList("UNCERTAIN", "EXISTING", "CREATED", "WATERMARK_BLOCKED").contains(state)) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (!"STARTING".equals(current.get("status")) || generation != number(current, "executionGeneration")
                    || !Objects.equals(hash, current.get("snapshotHash"))) throw error("ETL_STATE_CONFLICT", 409);
            JsonNode snapshot = owningSnapshot(current, hash);
            validateStepsAndLocks(id, current, inspectSnapshot(snapshot, "ETL_SNAPSHOT_CORRUPT", 503), "STARTING", generation);
            boolean declared = false;
            for (JsonNode node : snapshot.at("/definition/nodes")) {
                if ("JDBC_SINK".equals(node.path("kind").textValue()) && node.path("id").asText().equals(nodeId)
                        && "ON_RUN".equals(node.at("/config/tableCreation/mode").textValue())) declared = true;
            }
            if (!declared) throw error("ETL_STATE_CONFLICT", 409);
            long actorId = number(current, "createBy");
            String operation = "DDL_RUN:" + id + ":" + generation;
            String key = sha256(nodeId);
            String requestId = sha256(operation + ":" + key);
            String response = tableReceipt(nodeId, state).toString();
            if ("CREATED".equals(state)) {
                int changed = jdbc.update("UPDATE t_etl_request SET response_json=? WHERE id=? AND operation=? AND actor_id=?"
                                + " AND request_hash=? AND idempotency_key_hash=? AND response_json=?",
                        response, requestId, operation, actorId, hash, key, tableReceipt(nodeId, "UNCERTAIN").toString());
                if (changed != 1) throw error("ETL_STATE_CONFLICT", 409);
            } else {
                jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time)"
                        + " VALUES(?,?,?,?,?,?,?)", requestId, actorId, operation, key, hash, response, now());
            }
            return null;
        }));
    }

    private ObjectNode tableReceipt(String nodeId, String state) {
        ObjectNode row = json.createObjectNode().put("nodeId", nodeId).put("status", state);
        if ("UNCERTAIN".equals(state)) row.put("code", "ETL_TABLE_CREATION_UNCERTAIN");
        if ("WATERMARK_BLOCKED".equals(state)) row.put("code", "ETL_WATERMARK_TARGET_MISSING");
        return row;
    }

    private List<Map<String, Object>> tablePreparation(Map<String, Object> run) {
        String operation = "DDL_RUN:" + run.get("id") + ":" + number(run, "executionGeneration");
        List<Map<String, Object>> records = jdbc.query("SELECT id,idempotency_key_hash,response_json FROM t_etl_request"
                        + " WHERE operation=? AND actor_id=? AND request_hash=? LIMIT 9",
                (row, index) -> map("id", row.getString(1), "key", row.getString(2), "body", row.getString(3)),
                operation, number(run, "createBy"), run.get("snapshotHash"));
        if (records.isEmpty()) return Collections.emptyList();
        JsonNode snapshot = owningSnapshot(run, (String) run.get("snapshotHash"));
        Map<String, String> targets = new TreeMap<>();
        for (JsonNode node : snapshot.at("/definition/nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").textValue()) && "ON_RUN".equals(node.at("/config/tableCreation/mode").textValue())) {
                String key = node.get("id").textValue();
                targets.put(sha256(key), key);
            }
        }
        Map<String, Map<String, Object>> result = new TreeMap<>();
        for (Map<String, Object> record : records) {
            String key = (String) record.get("key");
            String node = targets.get(key);
            if (node == null || !sha256(operation + ":" + key).equals(record.get("id"))) throw error("ETL_SNAPSHOT_CORRUPT", 503);
            // Project only the exact known response shapes; never expose untrusted stored JSON.
            String state = "UNCERTAIN";
            for (String known : Arrays.asList("EXISTING", "CREATED", "WATERMARK_BLOCKED")) {
                if (tableReceipt(node, known).toString().equals(record.get("body"))) state = known;
            }
            result.put(node, objectMap(tableReceipt(node, state)));
        }
        return new ArrayList<>(result.values());
    }

    void checkTablePreparationLease(String runId, long generation, String hash) {
        checkLease(runId, generation, hash, true);
    }

    private Map<String, Object> checkLease(String runId, long expectedGeneration, String expectedSnapshotHash, boolean starting) {
        final String id;
        try { id = identifier(runId); }
        catch (EtlFlowException invalidIdentity) { throw error("ETL_STATE_CONFLICT", 409); }
        if (expectedGeneration <= 0L || expectedSnapshotHash == null || !expectedSnapshotHash.matches("[0-9a-fA-F]{64}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String hash = expectedSnapshotHash.toLowerCase(Locale.ROOT);
        return safely(() -> {
            try {
                return readOnlyTransaction(() -> {
                    Map<String, Object> current = run(id, false);
                    String phase = (String) current.get("status");
                    boolean eligible = starting ? "STARTING".equals(phase) : "RUNNING".equals(phase) || "COMMITTING".equals(phase);
                    if (!eligible || number(current, "executionGeneration") != expectedGeneration
                            || !hash.equals(current.get("snapshotHash"))) { throw error("ETL_STATE_CONFLICT", 409); }
                    Map<String, Object> published = version((String) current.get("flowId"), (String) current.get("versionId"), true);
                    if (!hash.equals(published.get("snapshotHash"))
                            || number(current, "versionNo") != number(published, "versionNo")
                            || number(current, "protocolVersion") != number(published, "protocolVersion")) {
                        throw error("ETL_SNAPSHOT_CORRUPT", 503);
                    }
                    Snapshot snapshot = inspectSnapshot((JsonNode) published.get("snapshot"), "ETL_SNAPSHOT_CORRUPT", 503);
                    validateStepsAndLocks(id, current, snapshot, phase, expectedGeneration);
                    return current;
                });
            } catch (EtlFlowException safeFailure) {
                if (safeFailure.getStatus() == 404) { throw error("ETL_STATE_CONFLICT", 409); }
                throw safeFailure;
            }
        });
    }

    /** Read-only admission input, including orphaned/unknown locks; never expires or repairs rows. */
    public boolean hasTargetLocks() {
        return safely(() -> transaction(() -> !jdbc.queryForList("SELECT target_key FROM t_etl_target_lock LIMIT 1", String.class).isEmpty()));
    }

    /** The caller must coordinate admission; this read alone is not a cross-executor write lock. */
    public boolean isTargetLocked(String targetKey) {
        if (targetKey == null || !targetKey.matches("[0-9a-fA-F]{64}")) { throw error("ETL_INVALID_ARGUMENT", 400); }
        final String key = targetKey.toLowerCase(Locale.ROOT);
        return safely(() -> transaction(() -> jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_target_lock WHERE target_key=?", Long.class, key) > 0L));
    }

    /**
     * Durable monotonic MAY_WRITE permit. The unique run/generation row is never cleared: the first
     * insert records permission may have reached the worker, and all later calls are replays.
     */
    public void recordWritePermit(String runId, long generation) {
        final String id = identifier(runId);
        positive(generation);
        safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != generation
                    || !Arrays.asList("STARTING", "RUNNING", "COMMITTING").contains(current.get("status"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            Long existing = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_permit WHERE run_id=? AND execution_generation=?",
                    Long.class, id, generation);
            if (existing != null && existing > 0L) return null;
            Timestamp timestamp = now();
            jdbc.update("INSERT INTO t_etl_run_permit (run_id,execution_generation,permit_delivered,create_time,update_time) VALUES(?,?,?,?,?)",
                    id, generation, true, timestamp, timestamp);
            return null;
        }));
    }

    public boolean permitDelivered(String runId, long generation) {
        final String id = identifier(runId);
        positive(generation);
        return safely(() -> transaction(() -> {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_permit WHERE run_id=? AND execution_generation=? AND permit_delivered=?",
                    Long.class, id, generation, true);
            return count != null && count > 0L;
        }));
    }

    /** Evidence-constrained reconciliation. This never rewrites execution result or UNKNOWN history. */
    public Map<String, Object> reconcileRun(long actorId, String runId, long expectedGeneration,
                                            String evidenceId, String decision, String idempotencyKey) {
        actor(actorId);
        final String id = identifier(runId);
        positive(expectedGeneration);
        final String evidence = text(evidenceId, 64, true);
        if (!identifierText(evidence, 64)) throw error("ETL_EVIDENCE_INVALID", 422);
        if (!"TARGET_COMMIT_CONFIRMED".equals(decision) && !"TARGET_NO_WRITE_CONFIRMED".equals(decision)) {
            throw error("ETL_EVIDENCE_INVALID", 422);
        }
        // Read immutable snapshot identity so the idempotency hash covers all contract inputs.
        Map<String, Object> requestRun = getRun(id);
        if (number(requestRun, "executionGeneration") != expectedGeneration) throw error("ETL_RECONCILE_CONFLICT", 409);
        String snapshotHash = (String) requestRun.get("snapshotHash");
        ObjectNode request = json.createObjectNode().put("runId", id).put("expectedGeneration", expectedGeneration)
                .put("evidenceId", evidence).put("decision", decision).put("snapshotHash", snapshotHash);
        String requestHash = contentHash(request);
        try {
            return idempotent(actorId, "RECONCILE:" + id, idempotencyKey, requestHash, "ETL_IDEMPOTENCY_CONFLICT", () -> {
                Map<String, Object> current = run(id, true);
                if (!"COMMIT_OUTCOME_UNKNOWN".equals(current.get("status"))
                        || number(current, "executionGeneration") != expectedGeneration) throw error("ETL_RECONCILE_CONFLICT", 409);
                if (!Objects.equals(snapshotHash, current.get("snapshotHash"))) throw error("ETL_RECONCILE_CONFLICT", 409);
                Map<String, Object> published = version((String) current.get("flowId"), (String) current.get("versionId"), true);
                if (!Objects.equals(snapshotHash, published.get("snapshotHash"))
                        || number(current, "versionNo") != number(published, "versionNo")
                        || number(current, "protocolVersion") != number(published, "protocolVersion")) {
                    throw error("ETL_EVIDENCE_INVALID", 422);
                }
                JsonNode snapshotJson = (JsonNode) published.get("snapshot");
                Snapshot snapshot = inspectSnapshot(snapshotJson, "ETL_SNAPSHOT_CORRUPT", 503);
                if (snapshot.targets.size() > 1) throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                validateStepsAndLocks(id, current, snapshot, "COMMIT_OUTCOME_UNKNOWN", expectedGeneration);
                List<Map<String, Object>> rows = jdbc.query("SELECT id,run_id,execution_generation,snapshot_hash,target_key,phase,adapter,verdict_class,observation_json,observation_hash "
                                + "FROM t_etl_run_evidence WHERE run_id=? AND execution_generation=?"
                                + " AND (phase='BASELINE' OR phase=(SELECT MAX(phase) FROM t_etl_run_evidence"
                                + " WHERE run_id=? AND execution_generation=? AND phase<>'BASELINE'))",
                        (row, index) -> map("id", row.getString(1), "runId", row.getString(2), "generation", row.getLong(3),
                                "snapshotHash", row.getString(4), "targetKey", row.getString(5), "phase", row.getString(6),
                                "adapter", row.getString(7), "verdict", row.getString(8), "observation", parse(row.getString(9)),
                                "observationHash", row.getString(10)), id, expectedGeneration, id, expectedGeneration);
                if (rows.size() != 2) throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                Map<String, Object> baseline = null, recheck = null;
                for (Map<String, Object> row : rows) {
                    if (!id.equals(row.get("runId")) || number(row, "generation") != expectedGeneration
                            || !Objects.equals(snapshotHash, row.get("snapshotHash"))) throw error("ETL_EVIDENCE_INVALID", 422);
                    String target = (String) row.get("targetKey");
                    if (target == null || !snapshot.targets.contains(target)) throw error("ETL_EVIDENCE_INVALID", 422);
                    if (!"COUNT_PK_DIGEST".equals(row.get("adapter")) || !"OBSERVED".equals(row.get("verdict"))) {
                        throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                    }
                    JsonNode observation = (JsonNode) row.get("observation");
                    String storedObservationHash = (String) row.get("observationHash");
                    if (storedObservationHash == null || !storedObservationHash.equals(EtlWatermarkStore.hash(observation.toString()))) {
                        throw error("ETL_EVIDENCE_INVALID", 422);
                    }
                    if (!observation.path("count").isIntegralNumber() || !observation.path("count").canConvertToLong()
                            || observation.path("count").asLong() < 0 || !observation.path("pkDigest").isTextual()
                            || !observation.path("pkDigest").asText().matches("[0-9a-f]{64}")) throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                    if (EtlRunEvidenceStore.isRecheck((String) row.get("phase"))) {
                        java.time.Instant sampled;
                        java.time.Instant unknownAt;
                        try {
                            sampled = java.time.Instant.parse(observation.path("sampledAt").asText());
                            unknownAt = java.time.Instant.parse((String) current.get("updateTime"));
                        } catch (RuntimeException invalid) { throw error("ETL_EVIDENCE_INVALID", 422); }
                        java.time.Instant nowInstant = java.time.Instant.now();
                        if (!sampled.isAfter(unknownAt) || sampled.isBefore(nowInstant.minusSeconds(900))
                                || sampled.isAfter(nowInstant.plusSeconds(5))) throw error("ETL_EVIDENCE_STALE", 409);
                        recheck = row;
                    } else if ("BASELINE".equals(row.get("phase"))) baseline = row;
                    else throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                }
                if (recheck == null) throw error("ETL_EVIDENCE_INVALID", 422);
                if (!evidence.equals(recheck.get("id"))) {
                    List<String> previous = jdbc.queryForList("SELECT phase FROM t_etl_run_evidence WHERE id=?"
                            + " AND run_id=? AND execution_generation=?", String.class, evidence, id, expectedGeneration);
                    if (previous.size() == 1 && EtlRunEvidenceStore.isRecheck(previous.get(0))) {
                        throw error("ETL_EVIDENCE_STALE", 409);
                    }
                    throw error("ETL_EVIDENCE_INVALID", 422);
                }
                if (baseline == null || !Objects.equals(baseline.get("targetKey"), recheck.get("targetKey"))) {
                    throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                }
                JsonNode re = (JsonNode) recheck.get("observation");
                boolean permit = permitDelivered(id, expectedGeneration);
                List<ObjectNode> reject = Collections.emptyList();
                if (EtlRejectSnapshotContract.supports(snapshotJson.path("capabilityVersion").asText())) {
                    reject = rejectObservations(current, deriveRejectPlan(snapshotJson, id, expectedGeneration, snapshotHash));
                }
                if ("TARGET_NO_WRITE_CONFIRMED".equals(decision) && !reject.isEmpty()
                        && !"NOT_PUBLISHED".equals(reject.get(0).path("status").asText())) {
                    throw error("ETL_STATE_CONFLICT", 409);
                }
                // COUNT_PK_DIGEST observes the entire table. An unrelated transaction can add
                // rows after MAY_WRITE, so only a run-bound commit receipt can prove success.
                JsonNode base = (JsonNode) baseline.get("observation");
                if (!"TARGET_NO_WRITE_CONFIRMED".equals(decision) || permit
                        || re.path("count").asLong() != base.path("count").asLong()
                        || !Objects.equals(re.path("pkDigest").asText(), base.path("pkDigest").asText())) {
                    throw error("ETL_EVIDENCE_INSUFFICIENT", 409);
                }
                String next = "FAILED";
                Timestamp ended = now();
                if (jdbc.update("UPDATE t_etl_run SET status=?,update_time=?,end_time=? WHERE id=? AND status=? AND execution_generation=?",
                        next, ended, ended, id, "COMMIT_OUTCOME_UNKNOWN", expectedGeneration) != 1) throw error("ETL_RECONCILE_CONFLICT", 409);
                if (jdbc.update("UPDATE t_etl_step_run SET status=?,update_time=? WHERE run_id=? AND status=? AND execution_generation=?",
                        next, ended, id, "COMMIT_OUTCOME_UNKNOWN", expectedGeneration) != snapshot.nodes.size()) throw error("ETL_STATE_CONFLICT", 409);
                if (jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?", id, expectedGeneration)
                        != snapshot.targets.size()) throw error("ETL_STATE_CONFLICT", 409);
                String auditId = uuid();
                jdbc.update("INSERT INTO t_etl_run_reconcile (id,run_id,execution_generation,evidence_id,decision,from_status,to_status,actor_id,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                        auditId, id, expectedGeneration, evidence, decision, "COMMIT_OUTCOME_UNKNOWN", next, actorId, ended);
                return map("id", auditId, "runId", id, "fromStatus", "COMMIT_OUTCOME_UNKNOWN", "toStatus", next,
                        "decision", decision, "evidenceId", evidence, "generation", expectedGeneration, "createTime", ended.toInstant().toString());
            });
        } catch (DataAccessException | TransactionException storageFailure) {
            throw error("ETL_EVIDENCE_UNAVAILABLE", 503);
        }
    }

    public Map<String, Object> transitionRun(String runId, long expectedGeneration, String expectedStatus, String nextStatus, OutcomeEvidence evidence) {
        return transitionRun(runId, expectedGeneration, expectedStatus, nextStatus, evidence, null, null);
    }

    Map<String, Object> transitionRun(String runId, long expectedGeneration, String expectedStatus, String nextStatus,
                                      OutcomeEvidence evidence, String expectedHash, EtlRunSession.SupervisorStop stop) {
        if (stop != null && (expectedGeneration < 2L || expectedHash == null
                || !("STARTING".equals(expectedStatus) || "RUNNING".equals(expectedStatus) || "COMMITTING".equals(expectedStatus))
                || !EtlNotifyOutbox.validSupervisorStop(nextStatus, stop.name()))) {
            throw error("ETL_ILLEGAL_TRANSITION", 409);
        }
        final String id = identifier(runId);
        positive(expectedGeneration);
        if (!STATES.contains(expectedStatus) || !STATES.contains(nextStatus) || evidence == null
                || !legal(expectedStatus, nextStatus, evidence)) { throw error("ETL_ILLEGAL_TRANSITION", 409); }
        return safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (!expectedStatus.equals(current.get("status")) || number(current, "executionGeneration") != expectedGeneration
                    || (stop != null && !expectedHash.equals(current.get("snapshotHash")))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            Map<String, Object> published = version((String) current.get("flowId"), (String) current.get("versionId"), true);
            if (!Objects.equals(current.get("snapshotHash"), published.get("snapshotHash"))
                    || number(current, "versionNo") != number(published, "versionNo")
                    || number(current, "protocolVersion") != number(published, "protocolVersion")) {
                throw error("ETL_SNAPSHOT_CORRUPT", 503);
            }
            JsonNode ownedSnapshot = (JsonNode) published.get("snapshot");
            Snapshot snapshot = inspectSnapshot(ownedSnapshot, "ETL_SNAPSHOT_CORRUPT", 503);
            validateStepsAndLocks(id, current, snapshot, expectedStatus, expectedGeneration);
            long nextGeneration = expectedGeneration;
            if ("QUEUED".equals(expectedStatus) && "STARTING".equals(nextStatus)) {
                if (expectedGeneration == Long.MAX_VALUE) { throw error("ETL_STATE_CONFLICT", 409); }
                nextGeneration++;
            }
            Timestamp now = now();
            boolean terminal = "SUCCEEDED".equals(nextStatus) || "FAILED".equals(nextStatus) || "CANCELLED".equals(nextStatus)
                    || "PARTIALLY_COMMITTED".equals(nextStatus);
            boolean settled = "SUCCEEDED".equals(nextStatus) || "FAILED".equals(nextStatus) || "CANCELLED".equals(nextStatus);
            if ("SUCCEEDED".equals(nextStatus)) markCheckpointPending(current, ownedSnapshot);
            if ("PARTIALLY_COMMITTED".equals(nextStatus)) {
                validatePartialCommitPrefix(id, snapshot, expectedGeneration, (String) current.get("snapshotHash"));
            }
            int changed = jdbc.update("UPDATE t_etl_run SET status=?,execution_generation=?,update_time=?,start_time=COALESCE(start_time,?),end_time=? WHERE id=? AND status=? AND execution_generation=?",
                    nextStatus, nextGeneration, now, "STARTING".equals(nextStatus) ? now : null, terminal ? now : null,
                    id, expectedStatus, expectedGeneration);
            if (changed != 1) { throw error("ETL_STATE_CONFLICT", 409); }
            changed = jdbc.update("UPDATE t_etl_step_run SET status=?,execution_generation=?,update_time=? WHERE run_id=? AND status=? AND execution_generation=?",
                    nextStatus, nextGeneration, now, id, expectedStatus, expectedGeneration);
            if (changed != snapshot.nodes.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            // The parent lock arbitrates claim/cancel. A never-claimed QUEUED generation has no
            // child or role permit; every later generation still needs Session closure evidence.
            boolean unclaimedNoWrite = "QUEUED".equals(expectedStatus) && expectedGeneration == 1L
                    && evidence == OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED;
            // A settled primary transaction does not settle an independently permitted REJECT role.
            // EXP-11D: a partial commit keeps the committed sinks' reservations; the uncommitted
            // ones are released only through releaseUncommittedSinkLocks with Session proof.
            if (settled && (unclaimedNoWrite
                    || !EtlRejectSnapshotContract.supports(ownedSnapshot.path("capabilityVersion").asText()))) {
                changed = jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?", id, expectedGeneration);
                if (changed != snapshot.targets.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            } else if (nextGeneration != expectedGeneration) {
                changed = jdbc.update("UPDATE t_etl_target_lock SET execution_generation=? WHERE run_id=? AND execution_generation=?", nextGeneration, id, expectedGeneration);
                if (changed != snapshot.targets.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            }
            if (NOTIFY_TERMINAL.contains(nextStatus)) {
                // Same transaction as the status CAS: the terminal fact and the intent cannot diverge.
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("runId", id);
                payload.put("status", nextStatus);
                if (stop != null) payload.put("supervisorStopCode", stop.name());
                // COMMIT_OUTCOME_UNKNOWN deliberately leaves end_time null, so the payload mirrors the row.
                payload.put("endTime", "COMMIT_OUTCOME_UNKNOWN".equals(nextStatus) ? null : now.toInstant().toString());
                EtlNotifyOutbox.enqueue(jdbc, json, id, nextGeneration, (String) current.get("snapshotHash"),
                        EtlNotifyOutbox.RUN_TERMINAL, payload, now, alertsEnabled);
            }
            return run(id, false);
        }));
    }

    /**
     * A claimed REJECT run that failed before any launch attempt has no child to close.
     * Only Service can mint this proof after its execution path can no longer launch.
     */
    public void releaseUnstartedRejectExecution(EtlRunService.UnstartedExecution proof) {
        if (proof == null || !proof.belongsTo(this) || proof.generation() < 2L
                || proof.snapshotHash() == null || !proof.snapshotHash().matches("[0-9a-f]{64}")) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String id = identifier(proof.runId());
        final long generation = proof.generation();
        final String hash = proof.snapshotHash();
        safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != generation || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            JsonNode ownedSnapshot = owningSnapshot(current, hash);
            if (!EtlRejectSnapshotContract.supports(ownedSnapshot.path("capabilityVersion").asText())) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            deriveRejectPlan(ownedSnapshot, id, generation, hash);
            Snapshot snapshot = inspectSnapshot(ownedSnapshot, "ETL_SNAPSHOT_CORRUPT", 503);
            String status = (String) current.get("status");
            if (!("FAILED".equals(status) || "CANCELLED".equals(status))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            validateStepsAndLocks(id, current, snapshot, status, generation);
            if (jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_result WHERE id=?", Long.class, id) != 0L
                    || jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_diagnostics WHERE id=?", Long.class, id) != 0L
                    || jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject WHERE id=?", Long.class, id) != 0L) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            int changed = jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?", id, generation);
            if (changed != snapshot.targets.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            return null;
        }));
    }

    /**
     * Release selected REJECT reservations only after the owning Session has durably accepted
     * RESULT, completed its ACK and observed its bound child exit. Missing/unknown observations
     * retain every root; primary rollback alone cannot prove that a role permit was never sent.
     */
    public void releaseClosedRejectExecution(EtlRunSession.ClosedExecution closed) {
        if (closed == null || !closed.belongsTo(this) || closed.generation() < 1L
                || closed.snapshotHash() == null || !closed.snapshotHash().matches("[0-9a-f]{64}")
                || closed.process() == null || closed.process().isAlive()) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String id = identifier(closed.runId());
        final long generation = closed.generation();
        final String hash = closed.snapshotHash();
        safely(() -> transaction(() -> {
            // Same lock order as all role/result mutations: parent run, owning version, observations.
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != generation || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            JsonNode ownedSnapshot = owningSnapshot(current, hash);
            if (!EtlRejectSnapshotContract.supports(ownedSnapshot.path("capabilityVersion").asText())) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            EtlRejectArtifactContract.Plan plan = deriveRejectPlan(ownedSnapshot, id, generation, hash);
            Snapshot snapshot = inspectSnapshot(ownedSnapshot, "ETL_SNAPSHOT_CORRUPT", 503);
            String status = (String) current.get("status");
            if (!("SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            validateStepsAndLocks(id, current, snapshot, status, generation);
            List<ObjectNode> summaries = jdbc.query("SELECT id,execution_generation,snapshot_hash,summary_json FROM t_etl_run_result WHERE id=?",
                    (row, index) -> readResultSummary(current, row.getString("id"), row.getLong("execution_generation"),
                            row.getString("snapshot_hash"), row.getString("summary_json")), id);
            List<ObjectNode> diagnostics = jdbc.query("SELECT id,execution_generation,snapshot_hash,diagnostics_json FROM t_etl_run_diagnostics WHERE id=?",
                    (row, index) -> readNodeDiagnostics(current, row.getString("id"), row.getLong("execution_generation"),
                            row.getString("snapshot_hash"), row.getString("diagnostics_json"), ownedSnapshot), id);
            List<ObjectNode> roles = rejectObservations(current, plan);
            if (summaries.size() != 1 || diagnostics.size() != 1 || roles.size() != 1) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            String target = summaries.get(0).path("targetState").asText();
            if (!("SUCCEEDED".equals(status) ? "COMMITTED".equals(target)
                    : "ROLLED_BACK".equals(target) || "NOT_STARTED".equals(target))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            String role = roles.get(0).path("status").asText();
            if (!("CONFIRMED".equals(role) || ("NOT_PUBLISHED".equals(role) && closed.neverPermitted()))
                    || closed.process().isAlive()) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            int changed = jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?", id, generation);
            if (changed != snapshot.targets.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            return null;
        }));
    }

    private Map<String, Object> idempotent(long actorId, String operation, String key, String requestHash, String conflictCode, Supplier<Map<String, Object>> write) {
        final String normalizedKey = text(key, 128, true);
        if (!identifierText(normalizedKey, 128)) throw error("ETL_INVALID_ARGUMENT", 400);
        final String keyHash = sha256(normalizedKey);
        ArrayNode identity = json.createArrayNode().add(actorId).add(operation).add(keyHash);
        final String requestId = sha256(identity.toString());
        try {
            return transaction(() -> {
                Map<String, Object> replay = replay(requestId, requestHash);
                if (replay != null) return replay;
                jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,response_json,create_time) VALUES(?,?,?,?,?,?,?)",
                        requestId, actorId, operation, keyHash, requestHash, "{}", now());
                Map<String, Object> result = write.get();
                // Only the stored copy can prove this was a manual create, not a pre-upgrade rerun.
                ObjectNode persisted = json.valueToTree(result);
                if (operation.startsWith("CREATE_RUN:")) persisted.put(MANUAL_RUN_MARKER, true);
                String response = encode(persisted, MAX_SNAPSHOT_BYTES, JsonScope.FLOW);
                if (jdbc.update("UPDATE t_etl_request SET response_json=? WHERE id=? AND request_hash=?", response, requestId, requestHash) != 1) {
                    throw error("ETL_STORE_UNAVAILABLE", 503);
                }
                return result;
            });
        } catch (DuplicateKeyException lostRace) {
            return safely(() -> transaction(() -> {
                Map<String, Object> replay = replay(requestId, requestHash);
                if (replay != null) return replay;
                throw error(conflictCode, 409);
            }));
        } catch (EtlFlowException safeFailure) {
            throw safeFailure;
        } catch (DataAccessException | TransactionException unsafeFailure) {
            throw error("ETL_STORE_UNAVAILABLE", 503);
        }
    }


    private Map<String, Object> replay(String requestId, String requestHash) {
        List<Map<String, Object>> rows = jdbc.query("SELECT request_hash,response_json FROM t_etl_request WHERE id=?", (row, index) ->
                map("hash", row.getString(1), "response", row.getString(2)), requestId);
        if (rows.isEmpty()) { return null; }
        if (!requestHash.equals(rows.get(0).get("hash"))) { throw error("ETL_IDEMPOTENCY_CONFLICT", 409); }
        JsonNode result = parse((String) rows.get(0).get("response"));
        if (!result.isObject() || !result.hasNonNull("id")) { throw error("ETL_STORE_UNAVAILABLE", 503); }
        Map<String, Object> replayed = objectMap(result);
        replayed.remove(MANUAL_RUN_MARKER);
        // EXP-14A: the persisted schema summary comes back as a JSON node with exact-big-integer
        // numerics. Normalizing it keeps a replay structurally identical to the first response.
        Object summary = replayed.get("schemaDiff");
        if (summary instanceof JsonNode && ((JsonNode) summary).isObject()) {
            JsonNode node = (JsonNode) summary;
            replayed.put("schemaDiff", summaryNode(node.path("verdict").asText(),
                    node.path("changeCount").asLong()));
        }
        return replayed;
    }

    private Map<String, Object> flow(String id, boolean forUpdate) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + FLOW_COLUMNS + ",definition_json FROM t_etl_flow WHERE id=?" + (forUpdate ? " FOR UPDATE" : ""),
                (row, index) -> {
                    Map<String, Object> result = FLOW_ROW.mapRow(row, index);
                    JsonNode definition = parse(row.getString("definition_json"));
                    if (!Objects.equals(result.get("definitionHash"), contentHash(definition, JsonScope.DEFINITION))) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
                    result.put("definition", definition);
                    return result;
                }, id);
        if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
        return rows.get(0);
    }

    /**
     * Adds the immutable binding view only when the version carries one. Historical versions keep
     * their old response shape; a partially written or tampered binding fails closed.
     */
    private Map<String, Object> exposeBinding(Map<String, Object> row, boolean withJson) {
        Object environment = row.remove("_environmentCode");
        Object hash = row.remove("_bindingsHash");
        Object encoded = row.remove("_bindingsJson");
        if (environment == null && hash == null && encoded == null) { return row; }
        if (!(environment instanceof String) || !(hash instanceof String)) {
            throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503);
        }
        if (!((String) hash).matches("[0-9a-f]{64}")) {
            throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503);
        }
        if (withJson) {
            if (!(encoded instanceof String)) { throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503); }
            String text = (String) encoded;
            if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BINDING_BYTES || !sha256(text).equals(hash)) {
                throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503);
            }
            JsonNode binding;
            try { binding = parse(text); }
            catch (RuntimeException invalid) { throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503); }
            if (!binding.isObject() || binding.path("schemaVersion").asInt() != 1
                    || !binding.path("entries").isArray()
                    || !environment.equals(binding.path("environment").path("code").asText())) {
                throw error("ETL_ENVIRONMENT_BINDING_CORRUPT", 503);
            }
            row.put("binding", binding);
        }
        row.put("environmentCode", environment);
        row.put("bindingsHash", hash);
        return row;
    }

    private void requireFlow(String id) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_flow WHERE id=?", Long.class, id) != 1L) { throw error("ETL_NOT_FOUND", 404); }
    }

    private Map<String, Object> version(String flow, String id, boolean withSnapshot) {
        // Admission, release, retry and recovery must never inherit historical display permissions.
        return version(flow, id, withSnapshot, EtlDagContract.Validation.REPLAY);
    }

    private Map<String, Object> version(String flow, String id, boolean withSnapshot, EtlDagContract.Validation validation) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + VERSION_DETAIL_COLUMNS + (withSnapshot ? ",snapshot_json" : "") + " FROM t_etl_flow_version WHERE flow_id=? AND id=?",
                (row, index) -> {
                    Map<String, Object> result = exposeBinding(VERSION_DETAIL_ROW.mapRow(row, index), true);
                    if (withSnapshot) {
                        String encoded = row.getString("snapshot_json");
                        if (encoded == null || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES
                                || !Objects.equals(result.get("snapshotHash"), sha256(encoded))) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
                        JsonNode snapshot = parse(encoded);
                        inspectSnapshot(snapshot, "ETL_SNAPSHOT_CORRUPT", 503, validation);
                        if (number(result, "protocolVersion") != snapshot.get("protocolVersion").longValue()) {
                            throw error("ETL_SNAPSHOT_CORRUPT", 503);
                        }
                        result.put("snapshot", snapshot);
                    }
                    return result;
                }, flow, id);
        if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
        return rows.get(0);
    }

    private Map<String, Object> releaseRecord(String flow, String id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + RELEASE_COLUMNS + " FROM t_etl_flow_release WHERE flow_id=? AND id=?",
                RELEASE_ROW, flow, id);
        if (rows.isEmpty()) { throw error("ETL_RELEASE_NOT_FOUND", 404); }
        return rows.get(0);
    }

    private Map<String, Object> latestRelease(String flow) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + RELEASE_COLUMNS
                        + " FROM t_etl_flow_release WHERE flow_id=? ORDER BY release_no DESC LIMIT 1",
                RELEASE_ROW, flow);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long nextReleaseNo(String flow) {
        Long previous = jdbc.queryForObject("SELECT COALESCE(MAX(release_no),0) FROM t_etl_flow_release WHERE flow_id=?", Long.class, flow);
        if (previous == null || previous == Long.MAX_VALUE) { throw error("ETL_STORE_UNAVAILABLE", 503); }
        return previous + 1L;
    }

    private Map<String, Object> run(String id, boolean forUpdate) {
        if (forUpdate) {
            List<Map<String, Object>> rows = jdbc.query("SELECT " + RUN_COLUMNS + " FROM t_etl_run WHERE id=? FOR UPDATE",
                    RUN_ROW, id);
            if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
            Map<String, Object> result = exposeParameters(rows.get(0));
            result.put("steps", jdbc.query("SELECT " + STEP_COLUMNS + " FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", STEP_ROW, id));
            return result;
        }
        // EXP-12B: the plain read exposes the rerun origin. FOR UPDATE keeps the legacy single-table
        // shape because PostgreSQL rejects an outer join on the nullable side of a locking read. The
        // derived table keeps the single-row primary read verbatim inside the join.
        List<Map<String, Object>> rows = jdbc.query("SELECT r." + RUN_COLUMNS.replace(",", ",r.")
                        + ",rr.rerun_of_run_id AS rerun_of_run_id FROM (SELECT " + RUN_COLUMNS
                        + " FROM t_etl_run WHERE id=?) r"
                        + " LEFT JOIN t_etl_run_rerun rr ON rr.run_id=r.id",
                (row, index) -> {
                    Map<String, Object> mapped = RUN_ROW.mapRow(row, index);
                    String rerunOf = row.getString("rerun_of_run_id");
                    if (rerunOf != null) { mapped.put("rerunOfRunId", rerunOf); }
                    return mapped;
                }, id);
        if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
        Map<String, Object> result = exposeParameters(rows.get(0));
        result.put("steps", jdbc.query("SELECT " + STEP_COLUMNS + " FROM t_etl_step_run WHERE run_id=? ORDER BY node_id,id", STEP_ROW, id));
        return result;
    }

    /**
     * Old releases persisted rerun responses in CREATE_RUN. Only a matching, already linked child
     * can be replayed. A manual run, even with the same actor, key and body, is never adopted.
     */
    private Map<String, Object> legacyRerun(long actorId, String key, String requestHash, Map<String, Object> parent) {
        List<String> responses = jdbc.queryForList("SELECT response_json FROM t_etl_request WHERE actor_id=?"
                        + " AND operation=? AND idempotency_key_hash=? AND request_hash=?", String.class,
                actorId, "CREATE_RUN:" + parent.get("flowId"), sha256(key), requestHash);
        if (responses.isEmpty()) return null;
        JsonNode response = parse(responses.get(0));
        String child = response.path("id").textValue();
        if (child == null) throw error("ETL_RUN_RERUN_CONFLICT", 409);
        if (child.equals(parent.get("id"))) return null;
        List<Map<String, Object>> links = jdbc.query("SELECT original_version_id,original_snapshot_hash,"
                        + "original_parameters_hash,create_by,rerun_of_run_id FROM t_etl_run_rerun WHERE run_id=?",
                (row, index) -> map("versionId", row.getString(1), "snapshotHash", row.getString(2),
                        "parametersHash", row.getString(3), "createBy", row.getLong(4), "parent", row.getString(5)), child);
        if (links.isEmpty()) {
            // A legacy process could have dispatched the run and stopped before writing its link.
            if (response.path(MANUAL_RUN_MARKER).booleanValue()) return null;
            throw error("ETL_RUN_RERUN_CONFLICT", 409);
        }
        Map<String, Object> link = links.get(0);
        if (!parent.get("id").equals(link.get("parent"))) return null;
        if (number(link, "createBy") != actorId || !Objects.equals(link.get("versionId"), parent.get("versionId"))
                || !Objects.equals(link.get("snapshotHash"), parent.get("snapshotHash"))
                || !Objects.equals(link.get("parametersHash"), parent.get("parametersHash"))) {
            throw error("ETL_RUN_RERUN_CONFLICT", 409);
        }
        Map<String, Object> replay = objectMap(response);
        replay.remove(MANUAL_RUN_MARKER);
        replay.put("rerunOfRunId", parent.get("id"));
        return replay;
    }

    /**
     * Promotes the frozen parameter text to a real JSON value and drops the raw columns. A legacy
     * run has neither, so its read shape stays byte-identical to the pre-parameter contract.
     */
    private Map<String, Object> exposeParameters(Map<String, Object> row) {
        Object encoded = row.remove("parametersJson");
        Object hash = row.remove("parametersHash");
        if (!(encoded instanceof String)) return row;
        JsonNode values = parse((String) encoded);
        if (values == null || !values.isObject()) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
        row.put("parameters", values);
        row.put("parametersHash", hash);
        return row;
    }

    /**
     * Parameter identity of one run. The frozen text is returned as a real JSON object so a
     * resolved INT64 or DECIMAL stays exact instead of being re-encoded through a double.
     */
    Map<String, Object> runParameters(String runId) {
        final String id = identifier(runId);
        return safely(() -> transaction(() -> {
            List<Map<String, Object>> rows = jdbc.query(
                    "SELECT parameters_json,parameters_hash FROM t_etl_run WHERE id=?", (row, index) -> {
                        String hash = row.getString("parameters_hash");
                        if (hash != null && !hash.matches("[0-9a-f]{64}")) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
                        return map("encoded", row.getString("parameters_json"), "hash", hash);
                    }, id);
            if (rows.isEmpty()) { throw error("ETL_NOT_FOUND", 404); }
            Object encoded = rows.get(0).get("encoded");
            JsonNode values = encoded instanceof String ? parse((String) encoded) : JsonNodeFactory.instance.nullNode();
            if (values != null && !values.isNull() && !values.isObject()) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
            return map("parameters", values == null ? JsonNodeFactory.instance.nullNode() : values,
                    "parametersHash", rows.get(0).get("hash"));
        }));
    }

    @SuppressWarnings("unchecked")
    private void validateStepsAndLocks(String runId, Map<String, Object> run, Snapshot snapshot, String status, long generation) {
        validateStepsAndLocks(runId, run, snapshot, status, generation, !"PARTIALLY_COMMITTED".equals(status));
    }

    @SuppressWarnings("unchecked")
    private void validateStepsAndLocks(String runId, Map<String, Object> run, Snapshot snapshot, String status, long generation,
                                       boolean allLocks) {
        List<Map<String, Object>> steps = (List<Map<String, Object>>) run.get("steps");
        if (steps.size() != snapshot.nodes.size()) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
        Set<String> nodeIds = new HashSet<>();
        for (Map<String, Object> step : steps) {
            String nodeId = (String) step.get("nodeId");
            if (!nodeIds.add(nodeId) || !Objects.equals(snapshot.nodes.get(nodeId), step.get("nodeKind"))
                    || !status.equals(step.get("status")) || number(step, "executionGeneration") != generation) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
        }
        List<Map<String, Object>> locks = jdbc.query("SELECT target_key,execution_generation FROM t_etl_target_lock WHERE run_id=?", (row, index) ->
                map("key", row.getString(1), "generation", row.getLong(2)), runId);
        Set<String> keys = new TreeSet<>();
        for (Map<String, Object> lock : locks) {
            if (!keys.add((String) lock.get("key")) || number(lock, "generation") != generation) { throw error("ETL_STATE_CONFLICT", 409); }
        }
        // EXP-11D: after the uncommitted reservations are released, a partially committed run may
        // EXP-11D: only a partially committed run may hold the commits-only reservation set.
        Set<String> expected = allLocks ? snapshot.targets : committedTargets(runId, snapshot);
        if (!keys.equals(expected)) { throw error("ETL_STATE_CONFLICT", 409); }
    }

    /**
     * EXP-11D: COMMITTING -> PARTIALLY_COMMITTED requires a durable committed prefix and nothing
     * unknown. Sinks without a row have not started, which is exactly the not-committed side.
     */
    private void validatePartialCommitPrefix(String runId, Snapshot snapshot, long generation, String hash) {
        if (snapshot.sinkTargets.size() < 2) { throw error("ETL_STATE_CONFLICT", 409); }
        List<Map<String, Object>> rows = sinkRows(runId);
        int committed = 0;
        for (Map<String, Object> row : rows) {
            if (number(row, "generation") != generation || !hash.equals(row.get("snapshotHash"))
                    || !snapshot.sinkTargets.containsKey(row.get("nodeId"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            if (!"COMMITTED".equals(row.get("status")) || !"COMMITTED".equals(row.get("targetState"))
                    || number(row, "commitOrder") != committed + 1L) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            committed++;
        }
        if (committed < 1 || committed >= snapshot.sinkTargets.size()) { throw error("ETL_STATE_CONFLICT", 409); }
    }

    /**
     * EXP-11D: release only the reservations of sinks that definitely did not commit. The caller
     * must be the owning closed Session; no HTTP, UI or DBA path can reach this primitive.
     */
    public void releaseUncommittedSinkLocks(EtlRunSession.ClosedExecution closed) {
        if (closed == null || !closed.belongsTo(this) || closed.generation() < 1L
                || closed.snapshotHash() == null || !closed.snapshotHash().matches("[0-9a-f]{64}")
                || closed.process() == null || closed.process().isAlive() || closed.rejectRole()) {
            throw error("ETL_STATE_CONFLICT", 409);
        }
        final String id = identifier(closed.runId());
        final long generation = closed.generation();
        final String hash = closed.snapshotHash();
        safely(() -> transaction(() -> {
            Map<String, Object> current = run(id, true);
            if (number(current, "executionGeneration") != generation || !hash.equals(current.get("snapshotHash"))) {
                throw error("ETL_STATE_CONFLICT", 409);
            }
            if (!"PARTIALLY_COMMITTED".equals(current.get("status"))) { throw error("ETL_STATE_CONFLICT", 409); }
            Snapshot snapshot = inspectSnapshot(owningSnapshot(current, hash), "ETL_SNAPSHOT_CORRUPT", 503);
            // The full reservation set still exists at this point; only the release below shrinks it.
            validateStepsAndLocks(id, current, snapshot, "PARTIALLY_COMMITTED", generation, true);
            Set<String> committed = committedTargets(id, snapshot);
            List<String> uncommitted = new ArrayList<>();
            for (String target : snapshot.targets) if (!committed.contains(target)) uncommitted.add(target);
            int changed = 0;
            if (!uncommitted.isEmpty()) {
                StringBuilder placeholders = new StringBuilder();
                List<Object> parameters = new ArrayList<>();
                parameters.add(id);
                parameters.add(generation);
                for (String target : uncommitted) {
                    if (placeholders.length() > 0) placeholders.append(',');
                    placeholders.append('?');
                    parameters.add(target);
                }
                changed = jdbc.update("DELETE FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?"
                        + " AND target_key IN (" + placeholders + ")", parameters.toArray());
                if (changed != snapshot.targets.size() - committed.size()) { throw error("ETL_STATE_CONFLICT", 409); }
            }
            return null;
        }));
    }

    /** Target keys of the sinks whose transaction is already durable, per the sink result table. */
    private Set<String> committedTargets(String runId, Snapshot snapshot) {
        Set<String> targets = new TreeSet<>();
        for (Map<String, Object> row : sinkRows(runId)) {
            String nodeId = (String) row.get("nodeId");
            String status = (String) row.get("status");
            String target = snapshot.sinkTargets.get(nodeId);
            if (target == null || !snapshot.targets.contains(target)) { throw error("ETL_STATE_CONFLICT", 409); }
            if ("COMMITTED".equals(status) && !targets.add(target)) { throw error("ETL_STATE_CONFLICT", 409); }
        }
        return targets;
    }

    /** Declared sink observations of one run, in commit order. */
    private List<Map<String, Object>> sinkRows(String runId) {
        return jdbc.query("SELECT id,run_id,node_id,execution_generation,snapshot_hash,target_key,commit_order,status,code,"
                        + "target_state,read_rows,batched_rows,value_bytes,elapsed_millis,sink_json FROM t_etl_run_sink_result"
                        + " WHERE run_id=? ORDER BY commit_order,node_id",
                (row, index) -> map("id", row.getString("id"), "runId", row.getString("run_id"),
                        "nodeId", row.getString("node_id"), "generation", row.getLong("execution_generation"),
                        "snapshotHash", row.getString("snapshot_hash"), "targetKey", row.getString("target_key"),
                        "commitOrder", row.getLong("commit_order"), "status", row.getString("status"),
                        "code", row.getString("code"), "targetState", row.getString("target_state"),
                        "readRows", row.getObject("read_rows"), "batchedRows", row.getObject("batched_rows"),
                        "valueBytes", row.getObject("value_bytes"), "elapsedMillis", row.getObject("elapsed_millis"),
                        "sinkJson", row.getString("sink_json")), runId);
    }

    private Snapshot inspectSnapshot(JsonNode node, String code, int status) {
        return inspectSnapshot(node, code, status, EtlDagContract.Validation.REPLAY);
    }

    private Snapshot inspectSnapshot(JsonNode node, String code, int status, EtlDagContract.Validation validation) {
        if (node == null || !node.isObject() || !supportedProtocol(node.get("protocolVersion"))
                || !node.path("definition").isObject()
                || !supportedProtocol(node.path("definition").get("protocolVersion"))
                || node.get("protocolVersion").intValue() != node.path("definition").get("protocolVersion").intValue()
                || !node.path("connections").isArray()
                || node.path("connections").size() > MAX_NODES || !node.path("targetKeys").isArray()
                || node.path("targetKeys").size() == 0 || node.path("targetKeys").size() > MAX_TARGETS) { throw error(code, status); }
        if (node.get("protocolVersion").intValue() == EtlChainContract.PROTOCOL_VERSION) {
            try {
                if (EtlRejectSnapshotContract.supports(node.path("capabilityVersion").asText())) EtlRejectSnapshotContract.validateSnapshot(node);
                else if (EtlDagPlanner.supports(node.path("capabilityVersion").asText())) {
                    EtlDagPlanner.validateSnapshot(node, this::resolveSubflow, validation);
                }
                else if (EtlFileOutputContract.supports(node.path("capabilityVersion").asText())) EtlFileOutputContract.validateSnapshot(node);
                else EtlChainPlanner.validateSnapshot(node);
            }
            catch (EtlGraphContract.ContractException unsafe) {
                // A stale frozen reference is a 409 state conflict, not a corrupt snapshot.
                if ("ETL_SUBFLOW_STALE".equals(unsafe.getCode())) { throw error("ETL_SUBFLOW_STALE", 409); }
                if ("ETL_SUBFLOW_INVALID".equals(unsafe.getCode())) { throw error("ETL_SUBFLOW_INVALID", 422); }
                throw error(code, status);
            }
        } else if (EtlJdbcCompiler.httpJdbcCapability(node.path("capabilityVersion").asText())) {
            try { EtlHttpSourceContract.validateP1Snapshot(node); }
            catch (EtlGraphContract.ContractException unsafe) { throw error(code, status); }
        }
        TreeSet<String> targets = new TreeSet<>();
        for (JsonNode key : node.path("targetKeys")) {
            if (!key.isTextual() || !key.textValue().matches("[0-9a-fA-F]{64}")) { throw error(code, status); }
            targets.add(key.textValue().toLowerCase(Locale.ROOT));
        }
        // EXP-11C: a v5 run and its step rows are keyed by the inlined nodes, never by the SUBFLOW node.
        JsonNode nodes = EtlDagPlanner.SUBFLOW_CAPABILITY.equals(node.path("capabilityVersion").asText())
                ? node.path("expandedDefinition").path("nodes") : node.path("definition").path("nodes");
        if (!nodes.isArray() || nodes.size() == 0 || nodes.size() > MAX_NODES) { throw error(code, status); }
        Map<String, String> identities = new LinkedHashMap<>();
        for (JsonNode step : nodes) {
            JsonNode id = step.get("id");
            JsonNode kind = step.get("kind");
            if (!step.isObject() || id == null || !id.isTextual() || !identifierText(id.textValue(), 128)
                    || kind == null || !kind.isTextual() || !identifierText(kind.textValue(), 64)
                    || identities.put(id.textValue(), kind.textValue()) != null) { throw error(code, status); }
        }
        // EXP-11D: the frozen per-sink target keys let a partial commit keep exactly the
        // reservations of the sinks whose transaction is already durable.
        Map<String, String> sinkTargets = new TreeMap<>();
        JsonNode declaredSinks = node.path("plan").path("sinks");
        if (declaredSinks.isArray()) {
            for (JsonNode sink : declaredSinks) {
                JsonNode nodeId = sink.get("nodeId");
                JsonNode identity = sink.has("tableIdentity") ? sink.get("tableIdentity") : sink.get("targetKey");
                if (nodeId == null || !nodeId.isTextual() || !identities.containsKey(nodeId.textValue())
                        || identity == null || !identity.isTextual() || !identity.textValue().matches("[0-9a-fA-F]{64}")) {
                    throw error(code, status);
                }
                sinkTargets.put(nodeId.textValue(), identity.textValue().toLowerCase(Locale.ROOT));
            }
        }
        return new Snapshot(targets, identities, sinkTargets);
    }

    /**
     * EXP-11C section 3.2: re-read one referenced published version. The row must exist, its recorded
     * hash must still match its snapshot text, and a missing or inconsistent row is staleness (409).
     */
    public EtlSubflowContract.Resolved resolveSubflow(String flowId, long versionNo) {
        if (flowId == null || versionNo < 1L) { throw error("ETL_SUBFLOW_INVALID", 422); }
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT snapshot_json,snapshot_hash,version_no FROM t_etl_flow_version WHERE flow_id=? AND version_no=?",
                (row, index) -> map("encoded", row.getString(1), "hash", row.getString(2), "versionNo", row.getLong(3)),
                flowId.toLowerCase(Locale.ROOT), versionNo);
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        String encoded = (String) row.get("encoded");
        String hash = (String) row.get("hash");
        if (encoded == null || hash == null || !hash.matches("[0-9a-f]{64}")
                || !hash.equals(sha256(encoded)) || number(row, "versionNo") != versionNo) {
            throw error("ETL_SUBFLOW_STALE", 409);
        }
        JsonNode snapshot;
        try { snapshot = parse(encoded); }
        catch (RuntimeException unsafe) { throw error("ETL_SUBFLOW_STALE", 409); }
        JsonNode definition = snapshot.path("definition");
        if (!definition.isObject()) { throw error("ETL_SUBFLOW_STALE", 409); }
        return new EtlSubflowContract.Resolved(definition.deepCopy(), hash);
    }

    private String definitionText(JsonNode definition) {
        if (definition == null || !definition.isObject()) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return encode(definition, MAX_DEFINITION_BYTES, JsonScope.DEFINITION);
    }

    private enum JsonScope { VALUE, DEFINITION, FLOW, SNAPSHOT }

    private Set<JsonNode> httpUrlOwners(JsonNode value, JsonScope scope) {
        Set<JsonNode> owners = Collections.newSetFromMap(new IdentityHashMap<JsonNode, Boolean>());
        JsonNode definition = scope == JsonScope.DEFINITION ? value : value.path("definition");
        if (scope == JsonScope.DEFINITION || scope == JsonScope.FLOW) {
            if (definition.path("nodes").isArray()) {
                for (JsonNode node : definition.path("nodes")) {
                    String nodeKind = node.path("kind").textValue();
                    if (("HTTP_SOURCE".equals(nodeKind)
                            || EtlRouteOutboundContract.HTTP_SINK.equals(nodeKind)
                            || EtlRouteOutboundContract.ELASTICSEARCH_SINK.equals(nodeKind)
                            || EtlRouteOutboundContract.OBJECT_STORAGE_SINK.equals(nodeKind))
                            && node.path("config").isObject()) {
                        owners.add(node.path("config"));
                    }
                }
            }
        } else if (scope == JsonScope.SNAPSHOT
                && (EtlJdbcCompiler.httpJdbcCapability(value.path("capabilityVersion").textValue())
                || EtlJdbcCompiler.httpChainCapability(value.path("capabilityVersion").textValue())
                || EtlFileOutputContract.httpSource(value.path("capabilityVersion").textValue()))) {
            JsonNode source = value.path("plan").path("source");
            JsonNode matching = null;
            if (source.isObject() && source.path("nodeId").isTextual() && definition.path("nodes").isArray()) {
                for (JsonNode node : definition.path("nodes")) {
                    if ("HTTP_SOURCE".equals(node.path("kind").textValue()) && source.path("nodeId").equals(node.path("id"))) {
                        if (matching != null) { throw error("ETL_UNSAFE_JSON", 400); }
                        matching = node.path("config");
                    }
                }
            }
            if (matching == null || !matching.isObject() || !httpUrl(matching.path("url")).equals(httpUrl(source.path("url")))) {
                throw error("ETL_UNSAFE_JSON", 400);
            }
            owners.add(matching);
            owners.add(source);
        } else if (scope == JsonScope.SNAPSHOT
                && EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(value.path("capabilityVersion").textValue())) {
            Map<String, JsonNode> defNodes = new LinkedHashMap<String, JsonNode>();
            if (definition.path("nodes").isArray()) {
                for (JsonNode node : definition.path("nodes")) {
                    if (node.path("id").isTextual()) defNodes.put(node.path("id").textValue(), node);
                }
            }
            JsonNode planSources = value.path("plan").path("sources");
            if (planSources.isArray()) {
                for (JsonNode source : planSources) {
                    if (!"HTTP_SOURCE".equals(source.path("kind").textValue())) continue;
                    JsonNode defNode = defNodes.get(source.path("nodeId").asText(""));
                    if (defNode == null || !"HTTP_SOURCE".equals(defNode.path("kind").textValue())
                            || !defNode.path("config").isObject()
                            || !httpUrl(defNode.path("config").path("url")).equals(httpUrl(source.path("url")))) {
                        throw error("ETL_UNSAFE_JSON", 400);
                    }
                    owners.add(defNode.path("config"));
                    owners.add(source);
                }
            }
            JsonNode planSinks = value.path("plan").path("sinks");
            if (planSinks.isArray()) {
                for (JsonNode sink : planSinks) {
                    String sinkKind = sink.path("kind").textValue();
                    if (!EtlRouteOutboundContract.HTTP_SINK.equals(sinkKind)
                            && !EtlRouteOutboundContract.ELASTICSEARCH_SINK.equals(sinkKind)
                            && !EtlRouteOutboundContract.OBJECT_STORAGE_SINK.equals(sinkKind)) continue;
                    JsonNode defNode = defNodes.get(sink.path("nodeId").asText(""));
                    JsonNode sinkCfg = sink.path("config");
                    if (defNode == null || !sinkKind.equals(defNode.path("kind").textValue())
                            || !defNode.path("config").isObject() || !sinkCfg.isObject()) {
                        throw error("ETL_UNSAFE_JSON", 400);
                    }
                    owners.add(defNode.path("config"));
                    owners.add(sinkCfg);
                }
            }
        }
        return owners;
    }

    private static String httpUrl(JsonNode value) {
        if (!value.isTextual()) { throw error("ETL_UNSAFE_JSON", 400); }
        try { return EtlHttpPolicy.persistenceUrl(value.textValue()); }
        catch (EtlFlowException invalid) { throw error("ETL_UNSAFE_JSON", 400); }
    }

    private String encode(JsonNode value, int limit, JsonScope scope) {
        if (value == null) { throw error("ETL_INVALID_SNAPSHOT", 422); }
        JsonNode canonical = canonical(value, false, 0, new int[]{0}, httpUrlOwners(value, scope));
        try {
            String encoded = json.writeValueAsString(canonical);
            if (encoded.getBytes(StandardCharsets.UTF_8).length > limit) { throw error("ETL_JSON_TOO_LARGE", 400); }
            return encoded;
        } catch (JsonProcessingException invalid) { throw error("ETL_INVALID_ARGUMENT", 400); }
    }

    private String contentHash(JsonNode value) {
        return contentHash(value, JsonScope.VALUE);
    }

    private String contentHash(JsonNode value, JsonScope scope) {
        return sha256(canonical(value, true, 0, new int[]{0}, httpUrlOwners(value, scope)).toString());
    }

    private JsonNode canonical(JsonNode value, boolean normalizeNumbers, int depth, int[] count, Set<JsonNode> httpUrlOwners) {
        if (value == null || value.isMissingNode() || depth > 64 || ++count[0] > 100000) { throw error("ETL_INVALID_ARGUMENT", 400); }
        if (value.isObject()) {
            ObjectNode object = json.createObjectNode();
            TreeSet<String> fields = new TreeSet<>();
            value.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                String normalized = field.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
                if ("oauthTokenUrl".equals(field) && httpUrlOwners.contains(value)) {
                    httpUrl(value.get(field));
                } else if ("requestBody".equals(field) && httpUrlOwners.contains(value)) {
                    // A JSON string escapes the object traversal below. Validate its keys before saving a draft.
                    if (!value.get(field).isTextual()) { throw error("ETL_UNSAFE_JSON", 400); }
                    try {
                        EtlFileSchema.validateHttpRequestBody(value.get(field).textValue());
                    } catch (EtlGraphContract.ContractException invalid) {
                        throw error("ETL_UNSAFE_JSON", 400);
                    }
                } else if (SENSITIVE_KEYS.contains(normalized)) {
                    if (!"url".equals(field) || !httpUrlOwners.contains(value)) { throw error("ETL_UNSAFE_JSON", 400); }
                    httpUrl(value.get(field));
                }
                object.set(field, canonical(value.get(field), normalizeNumbers, depth + 1, count, httpUrlOwners));
            }
            return object;
        }
        if (value.isArray()) {
            ArrayNode array = json.createArrayNode();
            for (JsonNode element : value) { array.add(canonical(element, normalizeNumbers, depth + 1, count, httpUrlOwners)); }
            return array;
        }
        if (value.isTextual()) {
            if (value.textValue().toLowerCase(Locale.ROOT).contains("jdbc:")) { throw error("ETL_UNSAFE_JSON", 400); }
            return value.deepCopy();
        }
        if (value.isNumber()) {
            try {
                BigDecimal numeric = new BigDecimal(value.asText());
                return normalizeNumbers ? DecimalNode.valueOf(numeric.stripTrailingZeros()) : value.deepCopy();
            } catch (NumberFormatException invalid) { throw error("ETL_INVALID_ARGUMENT", 400); }
        }
        if (value.isNull() || value.isBoolean()) { return value.deepCopy(); }
        throw error("ETL_INVALID_ARGUMENT", 400);
    }

    private JsonNode parse(String encoded) {
        if (encoded == null || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
        try {
            JsonNode node = json.readTree(encoded);
            if (node == null) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
            return node;
        } catch (JsonProcessingException invalid) { throw error("ETL_SNAPSHOT_CORRUPT", 503); }
    }

    /** Keep JSON subtrees as JsonNode, not lossy double-valued untyped Maps. */
    private Map<String, Object> objectMap(JsonNode node) {
        Map<String, Object> result = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            if (value.isNull()) { result.put(field.getKey(), null); }
            else if (value.isTextual()) { result.put(field.getKey(), value.textValue()); }
            else if (value.isIntegralNumber()) { result.put(field.getKey(), value.longValue()); }
            else if (value.isBoolean()) { result.put(field.getKey(), value.booleanValue()); }
            else if (value.isArray() && "steps".equals(field.getKey())) {
                List<Map<String, Object>> steps = new ArrayList<>();
                for (JsonNode step : value) { steps.add(objectMap(step)); }
                result.put(field.getKey(), steps);
            } else { result.put(field.getKey(), value); }
        }
        return result;
    }

    private static boolean legal(String from, String to, OutcomeEvidence evidence) {
        // EXP-11D: PARTIALLY_COMMITTED is absorbing. Only COMMITTING can enter it, and no further
        // transition or result rewrite is available to the application.
        if ("PARTIALLY_COMMITTED".equals(from)) return false;
        if ("PARTIALLY_COMMITTED".equals(to)) return "COMMITTING".equals(from) && evidence == OutcomeEvidence.NONE;
        boolean preCommit = "QUEUED".equals(from) || "STARTING".equals(from) || "RUNNING".equals(from) || "CANCEL_REQUESTED".equals(from);
        if ("FAILED".equals(to) || "CANCELLED".equals(to)) {
            return preCommit && (evidence == OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED
                    || evidence == OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        }
        if ("FAILED".equals(to) && evidence == OutcomeEvidence.TARGET_NO_WRITE_CONFIRMED) {
            return "COMMIT_OUTCOME_UNKNOWN".equals(from);
        }
        if ("SUCCEEDED".equals(to)) { return evidence == OutcomeEvidence.TARGET_COMMIT_CONFIRMED
                ? "COMMIT_OUTCOME_UNKNOWN".equals(from)
                : ("COMMITTING".equals(from) || "COMMIT_OUTCOME_UNKNOWN".equals(from)) && evidence == OutcomeEvidence.COMMIT_CONFIRMED; }
        if ("FAILED".equals(to) || "CANCELLED".equals(to)) {
            return preCommit && (evidence == OutcomeEvidence.PRE_COMMIT_ROLLBACK_CONFIRMED
                    || evidence == OutcomeEvidence.NO_WRITE_ATTEMPT_CONFIRMED);
        }
        if ("COMMIT_OUTCOME_UNKNOWN".equals(to)) { return preCommit || "COMMITTING".equals(from); }
        if ("CANCEL_REQUESTED".equals(to)) { return preCommit && !"CANCEL_REQUESTED".equals(from); }
        return ("QUEUED".equals(from) && "STARTING".equals(to)) || ("STARTING".equals(from) && "RUNNING".equals(to))
                || ("RUNNING".equals(from) && "COMMITTING".equals(to));
    }

    private <T> T transaction(Supplier<T> work) { return transactions.execute(status -> work.get()); }
    private <T> T readOnlyTransaction(Supplier<T> work) {
        TransactionTemplate reads = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        reads.setReadOnly(true);
        return reads.execute(status -> work.get());
    }
    private <T> T safely(Supplier<T> work) {
        try { return work.get(); }
        catch (EtlFlowException safeFailure) { throw safeFailure; }
        catch (DataAccessException | TransactionException unsafeFailure) { throw error("ETL_STORE_UNAVAILABLE", 503); }
    }
    private static void actor(long id) { positive(id); }
    private static void positive(long number) { if (number <= 0L) { throw error("ETL_INVALID_ARGUMENT", 400); } }
    private static String identifier(String id) {
        if (id == null || !id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return id.toLowerCase(Locale.ROOT);
    }
    private static boolean identifierText(String value, int limit) {
        return value != null && !value.isEmpty() && value.length() <= limit && value.equals(value.trim())
                && value.chars().noneMatch(Character::isISOControl);
    }
    private static String text(String value, int limit, boolean required) {
        String normalized = value == null ? "" : value.trim();
        if ((required && normalized.isEmpty()) || normalized.length() > limit || normalized.indexOf('\u0000') >= 0) { throw error("ETL_INVALID_ARGUMENT", 400); }
        return normalized;
    }
    private static long pageOffset(int page, int size) {
        if (page < 1 || page > 1000000 || size < 1 || size > 100) { throw error("ETL_INVALID_PAGE", 400); }
        return (long) (page - 1) * size;
    }
    private static boolean supportedProtocol(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt()
                && (node.intValue() == 1 || node.intValue() == EtlChainContract.PROTOCOL_VERSION);
    }
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static Timestamp now() { return new Timestamp(System.currentTimeMillis()); }
    private static EtlFlowException error(String code, int status) { return new EtlFlowException(code, status); }
    private static long number(Map<String, Object> row, String name) { return ((Number) row.get(name)).longValue(); }
    private static String sha256(String text) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) { hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16)); }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) { value.put((String) entries[i], entries[i + 1]); }
        return value;
    }
    private static Map<String, Object> page(int page, int size, Long total, List<Map<String, Object>> records) {
        return map("page", page, "pageSize", size, "total", total, "records", records);
    }
    private static String time(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant().toString();
    }
    private static final RowMapper<Map<String, Object>> FLOW_ROW = (row, index) -> map(
            "id", row.getString("id"), "name", row.getString("name"), "description", row.getString("description"),
            "revision", row.getLong("revision"), "definitionHash", row.getString("definition_hash"),
            "createBy", row.getLong("create_by"), "updateBy", row.getLong("update_by"), "createTime", time(row, "create_time"), "updateTime", time(row, "update_time"));
    private static final RowMapper<Map<String, Object>> VERSION_ROW = (row, index) -> map(
            "id", row.getString("id"), "flowId", row.getString("flow_id"), "versionNo", row.getLong("version_no"),
            "draftRevision", row.getLong("draft_revision"), "protocolVersion", row.getLong("protocol_version"), "snapshotHash", row.getString("snapshot_hash"),
            "createBy", row.getLong("create_by"), "createTime", time(row, "create_time"),
            "_environmentCode", row.getString("environment_code"),
            "_bindingsHash", row.getString("bindings_hash"));
    private static final RowMapper<Map<String, Object>> VERSION_DETAIL_ROW = (row, index) -> {
        Map<String, Object> result = VERSION_ROW.mapRow(row, index);
        result.put("_bindingsJson", row.getString("bindings_json"));
        return result;
    };
    private static final RowMapper<Map<String, Object>> RELEASE_ROW = (row, index) -> map(
            "id", row.getString("id"), "flowId", row.getString("flow_id"), "releaseNo", row.getLong("release_no"),
            "versionId", row.getString("version_id"), "versionNo", row.getLong("version_no"),
            "snapshotHash", row.getString("snapshot_hash"), "definitionHash", row.getString("definition_hash"),
            "protocolVersion", row.getLong("protocol_version"), "sourceKind", row.getString("source_kind"),
            "sourceRef", row.getString("source_ref"), "sourceCommit", row.getString("source_commit"),
            "sourceExportHash", row.getString("source_export_hash"), "action", row.getString("action"),
            "previousReleaseId", row.getString("previous_release_id"),
            "rollbackTargetReleaseId", row.getString("rollback_target_release_id"),
            "createBy", row.getLong("create_by"), "createTime", time(row, "create_time"));
    private static final RowMapper<Map<String, Object>> RUN_ROW = (row, index) -> map(
            "id", row.getString("id"), "flowId", row.getString("flow_id"), "versionId", row.getString("version_id"),
            "versionNo", row.getLong("version_no"), "protocolVersion", row.getLong("protocol_version"), "snapshotHash", row.getString("snapshot_hash"),
            "parametersJson", row.getString("parameters_json"), "parametersHash", row.getString("parameters_hash"),
            "status", row.getString("status"), "executionGeneration", row.getLong("execution_generation"), "createBy", row.getLong("create_by"),
            "createTime", time(row, "create_time"), "updateTime", time(row, "update_time"), "startTime", time(row, "start_time"), "endTime", time(row, "end_time"));
    private static final RowMapper<Map<String, Object>> STEP_ROW = (row, index) -> map(
            "id", row.getString("id"), "runId", row.getString("run_id"), "nodeId", row.getString("node_id"), "nodeKind", row.getString("node_kind"),
            "status", row.getString("status"), "executionGeneration", row.getLong("execution_generation"), "createTime", time(row, "create_time"), "updateTime", time(row, "update_time"));
    private static final class Snapshot {
        final Set<String> targets;
        final Map<String, String> nodes;
        final Map<String, String> sinkTargets;
        Snapshot(Set<String> targets, Map<String, String> nodes) { this(targets, nodes, Collections.emptyMap()); }
        Snapshot(Set<String> targets, Map<String, String> nodes, Map<String, String> sinkTargets) {
            this.targets = targets;
            this.nodes = nodes;
            this.sinkTargets = Collections.unmodifiableMap(new TreeMap<>(sinkTargets));
        }
    }

    /** Immutable release source reference supplied by the HTTP layer. */
    public static final class ReleaseSource {
        final String kind;
        final String ref;
        final String commit;
        final String exportHash;

        private ReleaseSource(String kind, String ref, String commit, String exportHash) {
            this.kind = kind;
            this.ref = ref;
            this.commit = commit;
            this.exportHash = exportHash;
        }

        public static ReleaseSource manual() { return new ReleaseSource("MANUAL", null, null, null); }

        public static ReleaseSource git(String ref, String commit) { return git(ref, commit, null); }

        public static ReleaseSource git(String ref, String commit, String exportHash) {
            return validated("GIT", ref, commit, exportHash);
        }

        public static ReleaseSource upload(String exportHash) { return validated("UPLOAD", null, null, exportHash); }

        /** Strict whitelist/field-combination validation; every failure maps to ETL_RELEASE_INVALID. */
        public static ReleaseSource parse(JsonNode source) {
            if (source == null || source.isNull()) { return manual(); }
            if (!source.isObject()) { throw error("ETL_RELEASE_INVALID", 422); }
            try { EtlGraphContract.fields(source, "kind", "ref", "commit", "exportHash"); }
            catch (EtlGraphContract.ContractException invalid) { throw error("ETL_RELEASE_INVALID", 422); }
            String kind = optional(source, "kind", 64);
            if (kind == null) { kind = "MANUAL"; }
            return validated(kind, optional(source, "ref", 200), optional(source, "commit", 64), optional(source, "exportHash", 64));
        }

        private static ReleaseSource validated(String kind, String ref, String commit, String exportHash) {
            if (!"GIT".equals(kind) && !"UPLOAD".equals(kind) && !"MANUAL".equals(kind)) {
                throw error("ETL_RELEASE_INVALID", 422);
            }
            String normalizedRef = blankToNull(ref);
            String normalizedCommit = blankToNull(commit);
            String normalizedExport = blankToNull(exportHash);
            if (normalizedRef != null && normalizedRef.length() > 200) { throw error("ETL_RELEASE_INVALID", 422); }
            if (normalizedCommit != null && !normalizedCommit.matches("[0-9a-fA-F]{7,64}")) { throw error("ETL_RELEASE_INVALID", 422); }
            if (normalizedExport != null && !normalizedExport.matches("[0-9a-fA-F]{64}")) { throw error("ETL_RELEASE_INVALID", 422); }
            if ("GIT".equals(kind) && (normalizedRef == null || normalizedCommit == null)) {
                throw error("ETL_RELEASE_INVALID", 422);
            }
            if ("UPLOAD".equals(kind) && normalizedExport == null) { throw error("ETL_RELEASE_INVALID", 422); }
            if ("MANUAL".equals(kind) && (normalizedRef != null || normalizedCommit != null || normalizedExport != null)) {
                throw error("ETL_RELEASE_INVALID", 422);
            }
            return new ReleaseSource(kind, normalizedRef,
                    normalizedCommit == null ? null : normalizedCommit.toLowerCase(Locale.ROOT),
                    normalizedExport == null ? null : normalizedExport.toLowerCase(Locale.ROOT));
        }

        private static String optional(JsonNode source, String field, int maximum) {
            JsonNode value = source.get(field);
            if (value == null || value.isNull()) { return null; }
            if (!value.isTextual() || value.textValue().trim().isEmpty() || value.textValue().length() > maximum) {
                throw error("ETL_RELEASE_INVALID", 422);
            }
            return value.textValue();
        }

        private static String blankToNull(String value) { return value == null || value.trim().isEmpty() ? null : value; }

        ObjectNode describe() {
            return JsonNodeFactory.instance.objectNode().put("kind", kind).put("ref", ref).put("commit", commit).put("exportHash", exportHash);
        }
    }

    /** Returns the bound project id for a flow, or null for a GLOBAL flow. */
    Long flowProjectId(String flowId) {
        if (flowId == null || flowId.trim().isEmpty()) return null;
        List<Long> rows = jdbc.queryForList("SELECT project_id FROM t_etl_flow_project WHERE flow_id=?",
                Long.class, flowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Resolved parameter identity supplied by the HTTP layer; already schema-checked and hashed. */
    public static final class ResolvedParameters {
        final ObjectNode values;
        final String hash;
        public ResolvedParameters(ObjectNode values, String hash) {
            if (values == null || hash == null || !hash.matches("[0-9a-f]{64}")) {
                throw error("ETL_INVALID_ARGUMENT", 400);
            }
            this.values = values;
            this.hash = hash;
        }
    }
}
