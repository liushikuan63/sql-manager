package com.sqlmanager.service;

import com.sqlmanager.common.security.EtlAssetException;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ETL definition assets (EXP-15C v9).
 *
 * <p>One mutable asset identity row with immutable version rows; one normalized reference fact
 * table; append-only share events plus a CAS share head; one lifecycle head per flow. All writes
 * follow the contract's global lock order: project rows → asset identity rows → share heads →
 * consumer heads → flow lifecycle heads → audit head last. Every mutation writes its audit event
 * in the same transaction and every write requires an idempotency key.
 */
@Service
public class EtlAssetService {

    public static final String GLOBAL = "GLOBAL";
    public static final String PROJECT = "PROJECT";
    public static final String DRAFT = "DRAFT";
    public static final String PUBLISHED = "PUBLISHED";
    public static final String ARCHIVED = "ARCHIVED";
    public static final String ACTIVE = "ACTIVE";
    public static final String IMMUTABLE = "IMMUTABLE";
    public static final String LATEST = "LATEST";
    public static final int FANOUT_LIMIT = 100;

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;
    private final OperationEventService audit;
    private final TransactionTemplate transaction;
    private final TransactionTemplate flowReads;

    public EtlAssetService(JdbcTemplate jdbc, ProjectAccessService access, OperationEventService audit,
                           PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.flowReads = new TransactionTemplate(manager);
        this.flowReads.setReadOnly(true);
        this.flowReads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    // ------------------------------------------------------------------ asset lifecycle

    public Map<String, Object> createAsset(String scopeType, Long scopeId, String name, String kind,
                                           String definitionJson, Long actorId, String globalRole,
                                           String idempotencyKey) {
        String normalized = normalizeName(name);
        long scope = resolveScope(scopeType, scopeId, actorId, globalRole, true);
        requireText(kind, "kind", 32);
        requireDefinition(definitionJson);
        requireKey(idempotencyKey);
        String hash = sha256("ASSET_CREATE|" + scopeType + "|" + scope + "|" + normalized + "|" + kind
                + "|" + sha256(definitionJson));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.asset.create", idempotencyKey, hash);
                if (replay != null) return replay;
                String id = UUID.randomUUID().toString();
                jdbc.update("INSERT INTO t_etl_asset (id,scope_type,scope_id,name,kind,current_version_no,"
                                + "revision,lifecycle_state,archived_at,created_by,created_at,updated_by,updated_at)"
                                + " VALUES (?,?,?,?,?,1,1,?,NULL,?,CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP)",
                        id, scopeType, scope, normalized, kind, DRAFT, actorId, actorId);
                appendVersion(assetLockedRow(id), 1L, definitionJson, actorId);
                Map<String, Object> reply = assetView(requireAsset(id), false);
                record(actorId, "etl.asset.create", idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_CREATE", id, normalized, scopeType, scope, 1L);
                return reply;
            });
        } catch (DuplicateKeyException duplicate) {
            Map<String, Object> replay = replay(actorId, "etl.asset.create", idempotencyKey, hash);
            if (replay != null) return replay;
            throw EtlAssetException.conflict("ETL_ASSET_NAME_CONFLICT", "同一作用域内已存在同名资产");
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public Map<String, Object> saveDraft(String assetId, String definitionJson, Long expectedRevision,
                                         Long actorId, String globalRole, String idempotencyKey) {
        requireUuid(assetId);
        requireDefinition(definitionJson);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        String hash = sha256("ASSET_SAVE|" + assetId + "|" + expectedRevision + "|" + sha256(definitionJson));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.asset.saveDraft", idempotencyKey, hash);
                if (replay != null) return replay;
                AssetRow asset = lockAsset(assetId);
                requireAssetWrite(asset, actorId, globalRole);
                if (ARCHIVED.equals(asset.lifecycleState)) {
                    throw EtlAssetException.conflict("ETL_ASSET_NOT_EDITABLE", "已归档的资产必须先取消归档才能编辑");
                }
                if (!Objects.equals(asset.revision, expectedRevision)) throw revisionConflict();
                long version = nextAssetVersion(assetId);
                appendVersion(asset, version, definitionJson, actorId);
                long revision = expectedRevision + 1L;
                if (jdbc.update("UPDATE t_etl_asset SET current_version_no=?,revision=?,updated_by=?,"
                                + "lifecycle_state='DRAFT',updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=?",
                        version, revision, actorId, assetId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = assetView(requireAsset(assetId), false);
                record(actorId, "etl.asset.saveDraft", idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_SAVE_DRAFT", assetId, asset.name, asset.scopeType,
                        asset.scopeId, version);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    /**
     * Publishes the current draft version. The fanout cap counts distinct current ACTIVE
     * flow-version owners with any ref (IMMUTABLE or LATEST) before any write. Above 100 the
     * transaction throws with zero writes. Only LATEST owners get a new immutable revision.
     */
    public Map<String, Object> publishAsset(String assetId, Long expectedRevision, Long actorId,
                                            String globalRole, String idempotencyKey) {
        requireUuid(assetId);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        String hash = sha256("ASSET_PUBLISH|" + assetId + "|" + expectedRevision);
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.asset.publish", idempotencyKey, hash);
                if (replay != null) return replay;
                AssetRow asset = lockAsset(assetId);
                requireAssetWrite(asset, actorId, globalRole);
                if (!DRAFT.equals(asset.lifecycleState)) {
                    throw EtlAssetException.conflict("ETL_ASSET_NOT_DRAFT", "只有 DRAFT 状态的资产可以发布");
                }
                if (!Objects.equals(asset.revision, expectedRevision)) throw revisionConflict();
                long version = asset.currentVersionNo == null ? 0L : asset.currentVersionNo;
                if (version < 1L) throw EtlAssetException.conflict("ETL_ASSET_NO_VERSION", "资产没有可发布的版本");
                // Lock and count all current ACTIVE consumers before touching any head.
                List<ConsumerOwner> owners = lockActiveConsumers(assetId);
                if (owners.size() > FANOUT_LIMIT) throw EtlAssetException.fanoutLimit();
                for (ConsumerOwner owner : owners) {
                    if (!LATEST.equals(owner.mode)) continue;
                    fanoutOwner(owner, assetId, version, actorId);
                }
                long revision = expectedRevision + 1L;
                if (jdbc.update("UPDATE t_etl_asset SET lifecycle_state='PUBLISHED',revision=?,updated_by=?,"
                                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=? AND lifecycle_state='DRAFT'",
                        revision, actorId, assetId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = assetView(requireAsset(assetId), false);
                record(actorId, "etl.asset.publish", idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_PUBLISH", assetId, asset.name, asset.scopeType, asset.scopeId, version);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public Map<String, Object> archiveAsset(String assetId, Long expectedRevision, Long actorId,
                                            String globalRole, String idempotencyKey) {
        requireUuid(assetId);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        String hash = sha256("ASSET_ARCHIVE|" + assetId + "|" + expectedRevision);
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.asset.archive", idempotencyKey, hash);
                if (replay != null) return replay;
                AssetRow asset = lockAsset(assetId);
                requireAssetWrite(asset, actorId, globalRole);
                if (!PUBLISHED.equals(asset.lifecycleState)) {
                    throw EtlAssetException.conflict("ETL_ASSET_NOT_PUBLISHED", "只有 PUBLISHED 状态的资产可以归档");
                }
                if (!Objects.equals(asset.revision, expectedRevision)) throw revisionConflict();
                if (activeIncomingRefs(assetId) > 0) {
                    throw EtlAssetException.conflict("ETL_ASSET_IN_USE", "资产仍被活动流程引用，不能归档");
                }
                long revision = expectedRevision + 1L;
                if (jdbc.update("UPDATE t_etl_asset SET lifecycle_state='ARCHIVED',archived_at=CURRENT_TIMESTAMP,"
                                + "revision=?,updated_by=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=?"
                                + " AND lifecycle_state='PUBLISHED'",
                        revision, actorId, assetId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = assetView(requireAsset(assetId), false);
                record(actorId, "etl.asset.archive", idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_ARCHIVE", assetId, asset.name, asset.scopeType, asset.scopeId,
                        asset.currentVersionNo);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public Map<String, Object> unarchiveAsset(String assetId, Long expectedRevision, Long actorId,
                                              String globalRole, String idempotencyKey) {
        requireUuid(assetId);
        requireRevision(expectedRevision);
        requireKey(idempotencyKey);
        String hash = sha256("ASSET_UNARCHIVE|" + assetId + "|" + expectedRevision);
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.asset.unarchive", idempotencyKey, hash);
                if (replay != null) return replay;
                AssetRow asset = lockAsset(assetId);
                requireAssetWrite(asset, actorId, globalRole);
                if (!ARCHIVED.equals(asset.lifecycleState)) {
                    throw EtlAssetException.conflict("ETL_ASSET_NOT_ARCHIVED", "只有 ARCHIVED 状态的资产可以取消归档");
                }
                if (!Objects.equals(asset.revision, expectedRevision)) throw revisionConflict();
                long revision = expectedRevision + 1L;
                if (jdbc.update("UPDATE t_etl_asset SET lifecycle_state='DRAFT',archived_at=NULL,revision=?,"
                                + "updated_by=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND revision=?"
                                + " AND lifecycle_state='ARCHIVED'",
                        revision, actorId, assetId, expectedRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = assetView(requireAsset(assetId), false);
                record(actorId, "etl.asset.unarchive", idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_UNARCHIVE", assetId, asset.name, asset.scopeType, asset.scopeId,
                        asset.currentVersionNo);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    // ------------------------------------------------------------------ sharing

    public Map<String, Object> grantShare(String assetId, Long targetProjectId, Long actorId,
                                          String globalRole, String idempotencyKey) {
        return changeShare(assetId, targetProjectId, "GRANT", actorId, globalRole, idempotencyKey);
    }

    public Map<String, Object> revokeShare(String assetId, Long targetProjectId, Long actorId,
                                           String globalRole, String idempotencyKey) {
        return changeShare(assetId, targetProjectId, "REVOKE", actorId, globalRole, idempotencyKey);
    }

    private Map<String, Object> changeShare(String assetId, Long targetProjectId, String action,
                                            Long actorId, String globalRole, String idempotencyKey) {
        requireUuid(assetId);
        requireKey(idempotencyKey);
        if (targetProjectId == null || targetProjectId < 1L) {
            throw EtlAssetException.invalid("ETL_ASSET_INVALID_PROJECT", "目标项目无效");
        }
        String operation = "etl.asset.share." + action.toLowerCase();
        String hash = sha256(operation + "|" + assetId + "|" + targetProjectId);
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, operation, idempotencyKey, hash);
                if (replay != null) return replay;
                AssetRow asset = lockAsset(assetId);
                requireAssetWrite(asset, actorId, globalRole);
                if (!PROJECT.equals(asset.scopeType)) {
                    throw EtlAssetException.conflict("ETL_ASSET_GLOBAL_NO_SHARE", "GLOBAL 资产不能共享到项目");
                }
                access.requireActiveProject(asset.scopeId);
                access.requireActiveProject(targetProjectId);
                if (asset.scopeId == targetProjectId.longValue()) {
                    throw EtlAssetException.invalid("ETL_ASSET_SAME_PROJECT", "不能在同一个项目内共享资产");
                }
                ShareRow share = lockShare(asset.scopeId, targetProjectId, assetId);
                long revision = share == null ? 1L : share.revision + 1L;
                String state = "GRANT".equals(action) ? "GRANTED" : "REVOKED";
                if (share == null) {
                    jdbc.update("INSERT INTO t_etl_asset_share_head (source_project_id,target_project_id,asset_id,"
                                    + "permission,state,revision,updated_at) VALUES (?,?,?,'READ',?,?,CURRENT_TIMESTAMP)",
                            asset.scopeId, targetProjectId, assetId, state, revision);
                } else {
                    if (jdbc.update("UPDATE t_etl_asset_share_head SET state=?,revision=?,updated_at=CURRENT_TIMESTAMP"
                                    + " WHERE source_project_id=? AND target_project_id=? AND asset_id=? AND revision=?",
                            state, revision, asset.scopeId, targetProjectId, assetId, share.revision) != 1) {
                        throw revisionConflict();
                    }
                }
                jdbc.update("INSERT INTO t_etl_asset_share_event (id,source_project_id,target_project_id,asset_id,"
                                + "permission,action,actor_id,request_id,created_at)"
                                + " VALUES (?,?,?,?,'READ',?,?,?,CURRENT_TIMESTAMP)",
                        UUID.randomUUID().toString(), asset.scopeId, targetProjectId, assetId, action,
                        actorId, idempotencyKey);
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("assetId", assetId);
                reply.put("sourceProjectId", asset.scopeId);
                reply.put("targetProjectId", targetProjectId);
                reply.put("state", state);
                reply.put("revision", revision);
                record(actorId, operation, idempotencyKey, hash, reply);
                appendAudit(actorId, "ASSET_SHARE_" + action, assetId, asset.name, asset.scopeType,
                        asset.scopeId, asset.currentVersionNo);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public List<Map<String, Object>> listShares(String assetId, Long actorId, String globalRole) {
        requireUuid(assetId);
        AssetRow asset = requireAsset(assetId);
        requireAssetWrite(asset, actorId, globalRole);
        List<Map<String, Object>> result = new ArrayList<>();
        jdbc.query("SELECT target_project_id,state,revision,updated_at FROM t_etl_asset_share_head"
                + " WHERE source_project_id=? AND asset_id=? ORDER BY target_project_id",
                rows -> {
                    Map<String, Object> share = new LinkedHashMap<>();
                    share.put("targetProjectId", rows.getLong(1));
                    share.put("state", rows.getString(2));
                    share.put("revision", rows.getLong(3));
                    share.put("updatedAt", rows.getTimestamp(4));
                    result.add(share);
                }, asset.scopeId, assetId);
        return result;
    }

    // ------------------------------------------------------------------ consumer references

    public static final class RefSpec {
        public final String refSlot;
        public final String assetId;
        public final String mode;
        public final Long versionNo;

        public RefSpec(String refSlot, String assetId, String mode, Long versionNo) {
            this.refSlot = refSlot;
            this.assetId = assetId;
            this.mode = mode;
            this.versionNo = versionNo;
        }
    }

    /** Resolve ownership even for an unpublished draft. Never infer GLOBAL from a missing flow. */
    public Map<String, Object> flowScope(String flowId, Long actorId, String globalRole) {
        requireUuid(flowId);
        return flowReads.execute(status -> {
            FlowProject project = readableFlowProject(flowId, actorId, globalRole);
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("flowId", flowId);
            scope.put("scopeType", project == null ? GLOBAL : PROJECT);
            scope.put("scopeId", project == null ? 0L : project.projectId);
            return scope;
        });
    }

    private FlowProject readableFlowProject(String flowId, Long actorId, String globalRole) {
        FlowProject project = jdbc.query("SELECT fp.project_id FROM t_etl_flow f"
                        + " LEFT JOIN t_etl_flow_project fp ON fp.flow_id=f.id WHERE f.id=?", rows -> {
                    if (!rows.next()) throw EtlAssetException.notFound();
                    long id = rows.getLong(1);
                    return rows.wasNull() ? null : new FlowProject(id);
                }, flowId);
        if (project == null) access.requireAdmin(globalRole);
        else access.requireRead(project.projectId, actorId, globalRole);
        return project;
    }

    /** A full replacement needs the head, its exact immutable refs and their visibility at one snapshot. */
    public Map<String, Object> getFlowRefs(String flowId, long flowVersionNo, Long actorId, String globalRole) {
        requireUuid(flowId);
        if (flowVersionNo < 1L) throw EtlAssetException.invalid("ETL_CONSUMER_INVALID_VERSION", "流程版本号无效");
        return flowReads.execute(status -> {
            FlowProject project = readableFlowProject(flowId, actorId, globalRole);
            ConsumerHead head = jdbc.query("SELECT h.revision,h.revision_id,c.id FROM t_etl_consumer_head h"
                            + " LEFT JOIN t_etl_consumer_revision c ON c.id=h.revision_id"
                            + " AND c.owner_type=h.owner_type AND c.flow_id=h.flow_id AND c.flow_version_no=h.flow_version_no"
                            + " WHERE h.owner_type='FLOW' AND h.flow_id=? AND h.flow_version_no=?", rows -> {
                        ConsumerHead current = new ConsumerHead();
                        if (!rows.next()) return current; // No head yet: CAS starts at zero.
                        current.revision = rows.getLong(1);
                        current.revisionId = rows.getString(2);
                        if (current.revision < 1L || rows.getString(3) == null) throw revisionConflict();
                        return current;
                    }, flowId, flowVersionNo);
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("flowId", flowId);
            reply.put("flowVersionNo", flowVersionNo);
            reply.put("headRevision", head.revision);
            reply.put("refs", head.revisionId == null ? new ArrayList<>() : readRevisionRefs(head.revisionId, project));
            return reply;
        });
    }

    private List<RefSpec> readRevisionRefs(String revisionId, FlowProject project) {
        // Never filter inaccessible rows: a partial array would silently delete them on the next PUT.
        List<RefSpec> refs = jdbc.query("SELECT r.ref_slot,r.asset_id,r.mode,v.version_no,a.scope_type,a.scope_id,"
                        + " p.id AS shared_source_id FROM t_etl_asset_ref r"
                        + " LEFT JOIN t_etl_asset a ON a.id=r.asset_id"
                        + " LEFT JOIN t_etl_asset_version v ON v.asset_id=r.asset_id"
                        + " AND v.version_no=r.resolved_asset_version_no"
                        + " LEFT JOIN t_etl_asset_share_head s ON s.asset_id=a.id AND s.source_project_id=a.scope_id"
                        + " AND s.target_project_id=? AND s.permission='READ' AND s.state='GRANTED'"
                        + " LEFT JOIN t_migration_project p ON p.id=s.source_project_id AND p.deleted=0"
                        + " WHERE r.consumer_revision_id=?", (rows, index) -> {
                    String scope = rows.getString("scope_type");
                    long owner = rows.getLong("scope_id");
                    boolean shared = rows.getObject("shared_source_id") != null;
                    boolean visible = project == null ? GLOBAL.equals(scope) && owner == 0L
                            : PROJECT.equals(scope) && (owner == project.projectId || shared);
                    if (!visible) throw EtlAssetException.forbidden();
                    long resolved = rows.getLong("version_no");
                    if (resolved < 1L) throw EtlAssetException.notFound();
                    String mode = rows.getString("mode");
                    return new RefSpec(rows.getString("ref_slot"), rows.getString("asset_id"), mode,
                            IMMUTABLE.equals(mode) ? resolved : null);
                }, project == null ? 0L : project.projectId, revisionId);
        return normalizeRefs(refs);
    }

    /**
     * Appends a complete new immutable consumer revision and CASes the owner head. Old revisions
     * and ref rows are never mutated. All referenced assets are locked first in id order.
     */
    public Map<String, Object> setFlowRefs(String flowId, long flowVersionNo, List<RefSpec> refs,
                                           Long expectedHeadRevision, Long actorId, String globalRole,
                                           String idempotencyKey) {
        requireUuid(flowId);
        requireKey(idempotencyKey);
        if (flowVersionNo < 1L) throw EtlAssetException.invalid("ETL_CONSUMER_INVALID_VERSION", "流程版本号无效");
        List<RefSpec> normalized = normalizeRefs(refs);
        String hash = sha256("CONSUMER_REFS|" + flowId + "|" + flowVersionNo + "|"
                + String.valueOf(expectedHeadRevision) + "|" + refsCanonical(normalized));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.consumer.setRefs", idempotencyKey, hash);
                if (replay != null) return replay;
                FlowProject project = flowProject(flowId);
                if (project != null) access.requireWrite(project.projectId, actorId, globalRole);
                lockProjectRow(project);
                List<AssetRow> assets = lockAssets(normalized.stream().map(r -> r.assetId)
                        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)));
                // Share heads are mutable gates: lock them after assets, before consumer head.
                lockShareHeads(project, assets);
                validateRefs(project, assets, normalized);
                ConsumerHead head = lockConsumerHead(flowId, flowVersionNo);
                long currentRevision = head == null ? 0L : head.revision;
                if (expectedHeadRevision != null && !Objects.equals(expectedHeadRevision, currentRevision)) {
                    throw revisionConflict();
                }
                long revisionNo = nextConsumerRevisionNo(flowId, flowVersionNo);
                String revisionId = UUID.randomUUID().toString();
                Map<String, Object> definition = definitionCopy(flowId, flowVersionNo);
                jdbc.update("INSERT INTO t_etl_consumer_revision (id,owner_type,flow_id,flow_version_no,"
                                + "revision_no,definition_json,definition_hash,created_by,created_at)"
                                + " VALUES (?,'FLOW',?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                        revisionId, flowId, flowVersionNo, revisionNo,
                        definition.get("json"), definition.get("hash"), actorId);
                for (RefSpec ref : normalized) {
                    AssetRow asset = byId(assets, ref.assetId);
                    long resolved = IMMUTABLE.equals(ref.mode) && ref.versionNo != null
                            ? ref.versionNo : currentVersion(asset);
                    jdbc.update("INSERT INTO t_etl_asset_ref (consumer_revision_id,ref_slot,asset_id,"
                                    + "resolved_asset_version_no,mode,request_id,created_at)"
                                    + " VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                            revisionId, ref.refSlot, ref.assetId, resolved, ref.mode, idempotencyKey);
                }
                if (head == null) {
                    jdbc.update("INSERT INTO t_etl_consumer_head (owner_type,flow_id,flow_version_no,"
                                    + "revision_id,revision,updated_at) VALUES ('FLOW',?,?,?,?,CURRENT_TIMESTAMP)",
                            flowId, flowVersionNo, revisionId, 1L);
                } else if (jdbc.update("UPDATE t_etl_consumer_head SET revision_id=?,revision=?,updated_at=CURRENT_TIMESTAMP"
                                + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=? AND revision=?",
                        revisionId, currentRevision + 1L, flowId, flowVersionNo, currentRevision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("flowId", flowId);
                reply.put("flowVersionNo", flowVersionNo);
                reply.put("revisionId", revisionId);
                reply.put("revisionNo", revisionNo);
                reply.put("revision", currentRevision + 1L);
                reply.put("refCount", normalized.size());
                record(actorId, "etl.consumer.setRefs", idempotencyKey, hash, reply);
                appendAudit(actorId, "CONSUMER_SET_REFS", flowId, "flow-" + flowVersionNo,
                        project == null ? GLOBAL : PROJECT, project == null ? 0L : project.projectId,
                        flowVersionNo);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    // ------------------------------------------------------------------ queries

    public List<Map<String, Object>> listAssets(String scopeType, Long scopeId, Long actorId, String globalRole) {
        long scope = resolveScope(scopeType, scopeId, actorId, globalRole, false);
        List<Map<String, Object>> result = new ArrayList<>();
        jdbc.query("SELECT id,scope_type,scope_id,name,kind,current_version_no,revision,lifecycle_state,"
                        + "archived_at,created_at,updated_at FROM t_etl_asset WHERE scope_type=? AND scope_id=?"
                        + " ORDER BY name,id",
                rows -> {
                    AssetRow row = mapAsset(rows);
                    result.add(assetView(row, false));
                }, scopeType, scope);
        return result;
    }

    public Map<String, Object> getAsset(String assetId, Long actorId, String globalRole) {
        requireUuid(assetId);
        AssetRow asset = requireAsset(assetId);
        requireAssetRead(asset, actorId, globalRole);
        return assetView(asset, true);
    }

    public List<Map<String, Object>> listAssetVersions(String assetId, Long actorId, String globalRole) {
        requireUuid(assetId);
        AssetRow asset = requireAsset(assetId);
        requireAssetRead(asset, actorId, globalRole);
        List<Map<String, Object>> result = new ArrayList<>();
        jdbc.query("SELECT version_no,definition_hash,created_by,created_at FROM t_etl_asset_version"
                + " WHERE asset_id=? ORDER BY version_no", rows -> {
            Map<String, Object> version = new LinkedHashMap<>();
            version.put("versionNo", rows.getLong(1));
            version.put("definitionHash", rows.getString(2));
            version.put("createdBy", rows.getLong(3));
            version.put("createdAt", rows.getTimestamp(4));
            version.put("current", Objects.equals(asset.currentVersionNo, rows.getLong(1)));
            result.add(version);
        }, assetId);
        return result;
    }

    /** Current consumers of an asset, restricted to projects the caller may read. */
    public List<Map<String, Object>> listConsumers(String assetId, Long actorId, String globalRole) {
        requireUuid(assetId);
        AssetRow asset = requireAsset(assetId);
        requireAssetRead(asset, actorId, globalRole);
        List<Map<String, Object>> result = new ArrayList<>();
        boolean admin = access.isAdmin(globalRole);
        jdbc.query("SELECT ch.flow_id,ch.flow_version_no,ch.revision,COALESCE(lh.lifecycle_state,'ACTIVE')"
                        + " FROM t_etl_consumer_head ch JOIN t_etl_asset_ref r ON r.consumer_revision_id=ch.revision_id"
                        + " LEFT JOIN t_etl_flow_lifecycle_head lh ON lh.flow_id=ch.flow_id"
                        + " WHERE r.asset_id=? ORDER BY ch.flow_id,ch.flow_version_no",
                rows -> {
                    String flowId = rows.getString(1);
                    if (!admin) {
                        Long projectId = flowProjectId(flowId);
                        if (projectId == null || access.member(projectId, actorId) == null) return;
                    }
                    Map<String, Object> consumer = new LinkedHashMap<>();
                    consumer.put("flowId", flowId);
                    consumer.put("flowVersionNo", rows.getLong(2));
                    consumer.put("revision", rows.getLong(3));
                    consumer.put("lifecycleState", rows.getString(4));
                    result.add(consumer);
                }, assetId);
        return result;
    }

    // ------------------------------------------------------------------ flow ownership and lifecycle

    /** Binds a flow to a project, or transfers it when the current revision matches. */
    public Map<String, Object> bindFlowProject(String flowId, Long projectId, Long expectedRevision,
                                               Long actorId, String globalRole, String idempotencyKey) {
        requireUuid(flowId);
        requireKey(idempotencyKey);
        if (!access.isAdmin(globalRole)) throw EtlAssetException.forbidden();
        if (projectId == null || projectId < 1L) {
            throw EtlAssetException.invalid("ETL_FLOW_INVALID_PROJECT", "项目无效");
        }
        String hash = sha256("FLOW_BIND|" + flowId + "|" + projectId + "|" + String.valueOf(expectedRevision));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.flow.bindProject", idempotencyKey, hash);
                if (replay != null) return replay;
                access.requireActiveProject(projectId);
                lockProjectRow(new FlowProject(projectId));
                List<String> flow = jdbc.queryForList("SELECT id FROM t_etl_flow WHERE id=? FOR UPDATE",
                        String.class, flowId);
                if (flow.isEmpty()) throw EtlAssetException.notFound();
                Map<String, Object> current = jdbc.query("SELECT project_id,revision FROM t_etl_flow_project"
                                + " WHERE flow_id=? FOR UPDATE",
                        (rs, index) -> {
                            Map<String, Object> value = new LinkedHashMap<>();
                            value.put("projectId", rs.getLong(1));
                            value.put("revision", rs.getLong(2));
                            return value;
                        }, flowId).stream().findFirst().orElse(null);
                long revision;
                if (current == null) {
                    if (expectedRevision != null) throw revisionConflict();
                    jdbc.update("INSERT INTO t_etl_flow_project (flow_id,project_id,revision,created_by,created_at)"
                            + " VALUES (?,?,1,?,CURRENT_TIMESTAMP)", flowId, projectId, actorId);
                    revision = 1L;
                } else {
                    if (!Objects.equals(expectedRevision, current.get("revision"))) throw revisionConflict();
                    revision = ((Number) current.get("revision")).longValue() + 1L;
                    if (jdbc.update("UPDATE t_etl_flow_project SET project_id=?,revision=?"
                                    + " WHERE flow_id=? AND revision=?",
                            projectId, revision, flowId, current.get("revision")) != 1) {
                        throw revisionConflict();
                    }
                }
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("flowId", flowId);
                reply.put("projectId", projectId);
                reply.put("revision", revision);
                record(actorId, "etl.flow.bindProject", idempotencyKey, hash, reply);
                appendFlowAudit(actorId, current == null ? "FLOW_PROJECT_BIND" : "FLOW_PROJECT_TRANSFER",
                        flowId, "flow", PROJECT, projectId);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    /** Archives a flow: pins every current outgoing binding in a new revision, then CASes lifecycle. */
    public Map<String, Object> archiveFlow(String flowId, Long expectedRevision, Long actorId,
                                           String globalRole, String idempotencyKey) {
        requireUuid(flowId);
        requireKey(idempotencyKey);
        String hash = sha256("FLOW_ARCHIVE|" + flowId + "|" + String.valueOf(expectedRevision));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.flow.archive", idempotencyKey, hash);
                if (replay != null) return replay;
                FlowProject project = flowProject(flowId);
                if (project != null) access.requireWrite(project.projectId, actorId, globalRole);
                lockProjectRow(project);
                List<Long> versions = jdbc.queryForList("SELECT flow_version_no FROM t_etl_consumer_head"
                        + " WHERE owner_type='FLOW' AND flow_id=? ORDER BY flow_version_no", Long.class, flowId);
                for (Long version : versions) {
                    ConsumerHead head = lockConsumerHead(flowId, version);
                    if (head == null) continue;
                    pinConsumerRevision(flowId, version, head, actorId);
                }
                FlowLifecycle lifecycle = lockFlowLifecycle(flowId);
                long revision;
                if (lifecycle == null) {
                    if (expectedRevision != null && expectedRevision != 0L) throw revisionConflict();
                    jdbc.update("INSERT INTO t_etl_flow_lifecycle_head (flow_id,lifecycle_state,revision,"
                            + "archived_at,updated_at) VALUES (?,'ARCHIVED',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", flowId);
                    revision = 1L;
                } else {
                    if (expectedRevision != null && !Objects.equals(expectedRevision, lifecycle.revision)) {
                        throw revisionConflict();
                    }
                    revision = lifecycle.revision + 1L;
                    if (jdbc.update("UPDATE t_etl_flow_lifecycle_head SET lifecycle_state='ARCHIVED',"
                                    + "archived_at=CURRENT_TIMESTAMP,revision=?,updated_at=CURRENT_TIMESTAMP"
                                    + " WHERE flow_id=? AND revision=?",
                            revision, flowId, lifecycle.revision) != 1) {
                        throw revisionConflict();
                    }
                }
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("flowId", flowId);
                reply.put("lifecycleState", ARCHIVED);
                reply.put("revision", revision);
                record(actorId, "etl.flow.archive", idempotencyKey, hash, reply);
                appendFlowAudit(actorId, "FLOW_ARCHIVE", flowId, "flow",
                        project == null ? GLOBAL : PROJECT, project == null ? 0L : project.projectId);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public Map<String, Object> unarchiveFlow(String flowId, Long expectedRevision, Long actorId,
                                             String globalRole, String idempotencyKey) {
        requireUuid(flowId);
        requireKey(idempotencyKey);
        String hash = sha256("FLOW_UNARCHIVE|" + flowId + "|" + String.valueOf(expectedRevision));
        try {
            return transaction.execute(status -> {
                Map<String, Object> replay = replay(actorId, "etl.flow.unarchive", idempotencyKey, hash);
                if (replay != null) return replay;
                FlowProject project = flowProject(flowId);
                if (project != null) access.requireWrite(project.projectId, actorId, globalRole);
                lockProjectRow(project);
                FlowLifecycle lifecycle = lockFlowLifecycle(flowId);
                if (lifecycle == null || !ARCHIVED.equals(lifecycle.state)) {
                    throw EtlAssetException.conflict("ETL_FLOW_NOT_ARCHIVED", "流程未归档");
                }
                if (!Objects.equals(expectedRevision, lifecycle.revision)) throw revisionConflict();
                long revision = lifecycle.revision + 1L;
                if (jdbc.update("UPDATE t_etl_flow_lifecycle_head SET lifecycle_state='ACTIVE',archived_at=NULL,"
                                + "revision=?,updated_at=CURRENT_TIMESTAMP WHERE flow_id=? AND revision=?",
                        revision, flowId, lifecycle.revision) != 1) {
                    throw revisionConflict();
                }
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("flowId", flowId);
                reply.put("lifecycleState", ACTIVE);
                reply.put("revision", revision);
                record(actorId, "etl.flow.unarchive", idempotencyKey, hash, reply);
                appendFlowAudit(actorId, "FLOW_UNARCHIVE", flowId, "flow",
                        project == null ? GLOBAL : PROJECT, project == null ? 0L : project.projectId);
                return reply;
            });
        } catch (AuditUnavailableException unavailable) {
            throw EtlAssetException.unavailable();
        }
    }

    public Map<String, Object> flowLifecycle(String flowId, Long actorId, String globalRole) {
        requireUuid(flowId);
        FlowProject project = flowProject(flowId);
        if (project != null) access.requireRead(project.projectId, actorId, globalRole);
        FlowLifecycle lifecycle = lockFlowLifecycle(flowId);
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("flowId", flowId);
        reply.put("lifecycleState", lifecycle == null ? ACTIVE : lifecycle.state);
        reply.put("revision", lifecycle == null ? 0L : lifecycle.revision);
        return reply;
    }

    private void pinConsumerRevision(String flowId, long flowVersionNo, ConsumerHead head, Long actorId) {
        Map<String, Object> definition = definitionCopy(flowId, flowVersionNo);
        long revisionNo = nextConsumerRevisionNo(flowId, flowVersionNo);
        String revisionId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO t_etl_consumer_revision (id,owner_type,flow_id,flow_version_no,revision_no,"
                        + "definition_json,definition_hash,created_by,created_at)"
                        + " VALUES (?,'FLOW',?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                revisionId, flowId, flowVersionNo, revisionNo, definition.get("json"),
                definition.get("hash"), actorId);
        List<Object[]> refs = jdbc.query("SELECT ref_slot,asset_id,resolved_asset_version_no,request_id"
                        + " FROM t_etl_asset_ref WHERE consumer_revision_id=? ORDER BY ref_slot",
                (rs, index) -> new Object[]{rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)},
                head.revisionId);
        for (Object[] ref : refs) {
            jdbc.update("INSERT INTO t_etl_asset_ref (consumer_revision_id,ref_slot,asset_id,"
                            + "resolved_asset_version_no,mode,request_id,created_at)"
                            + " VALUES (?,?,?,?, 'IMMUTABLE',?,CURRENT_TIMESTAMP)",
                    revisionId, ref[0], ref[1], ref[2], ref[3]);
        }
        if (jdbc.update("UPDATE t_etl_consumer_head SET revision_id=?,revision=?,updated_at=CURRENT_TIMESTAMP"
                        + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=? AND revision=?",
                revisionId, head.revision + 1L, flowId, flowVersionNo, head.revision) != 1) {
            throw revisionConflict();
        }
    }

    private FlowLifecycle lockFlowLifecycle(String flowId) {
        List<FlowLifecycle> rows = jdbc.query("SELECT lifecycle_state,revision FROM t_etl_flow_lifecycle_head"
                        + " WHERE flow_id=? FOR UPDATE",
                (rs, index) -> {
                    FlowLifecycle lifecycle = new FlowLifecycle();
                    lifecycle.state = rs.getString(1);
                    lifecycle.revision = rs.getLong(2);
                    return lifecycle;
                }, flowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ fanout internals

    private static final class ConsumerOwner {
        String flowId;
        long flowVersionNo;
        String revisionId;
        long headRevision;
        String mode;
    }

    private List<ConsumerOwner> lockActiveConsumers(String assetId) {
        List<ConsumerOwner> owners = new ArrayList<>();
        Set<String> distinct = new LinkedHashSet<>();
        List<ConsumerOwner> candidates = new ArrayList<>();
        jdbc.query("SELECT ch.flow_id,ch.flow_version_no,ch.revision_id,ch.revision,"
                        + " (SELECT MAX(r2.mode) FROM t_etl_asset_ref r2 WHERE r2.consumer_revision_id=ch.revision_id"
                        + " AND r2.asset_id=?) AS mode"
                        + " FROM t_etl_consumer_head ch"
                        + " JOIN t_etl_asset_ref r ON r.consumer_revision_id=ch.revision_id AND r.asset_id=?"
                        + " LEFT JOIN t_etl_flow_lifecycle_head lh ON lh.flow_id=ch.flow_id"
                        + " WHERE COALESCE(lh.lifecycle_state,'ACTIVE')='ACTIVE'"
                        + " ORDER BY ch.flow_id,ch.flow_version_no",
                rows -> {
                    ConsumerOwner owner = new ConsumerOwner();
                    owner.flowId = rows.getString(1);
                    owner.flowVersionNo = rows.getLong(2);
                    owner.revisionId = rows.getString(3);
                    owner.headRevision = rows.getLong(4);
                    owner.mode = rows.getString(5);
                    candidates.add(owner);
                }, assetId, assetId);
        for (ConsumerOwner candidate : candidates) {
            String key = candidate.flowId + "#" + candidate.flowVersionNo;
            if (!distinct.add(key)) continue;
            // Lock each head in the contract's consumer-head order before any write or count.
            List<Long> locked = jdbc.queryForList("SELECT revision FROM t_etl_consumer_head"
                            + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=? FOR UPDATE",
                    Long.class, candidate.flowId, candidate.flowVersionNo);
            if (locked.size() == 1) owners.add(candidate);
        }
        return owners;
    }

    /** Copies one LATEST owner's current revision into a new revision pointing at the new version. */
    private void fanoutOwner(ConsumerOwner owner, String assetId, long newVersion, Long actorId) {
        Map<String, Object> definition = definitionCopy(owner.flowId, owner.flowVersionNo);
        long revisionNo = nextConsumerRevisionNo(owner.flowId, owner.flowVersionNo);
        String newRevisionId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO t_etl_consumer_revision (id,owner_type,flow_id,flow_version_no,revision_no,"
                        + "definition_json,definition_hash,created_by,created_at)"
                        + " VALUES (?,'FLOW',?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                newRevisionId, owner.flowId, owner.flowVersionNo, revisionNo,
                definition.get("json"), definition.get("hash"), actorId);
        List<Object[]> refs = jdbc.query("SELECT ref_slot,asset_id,resolved_asset_version_no,mode,request_id"
                        + " FROM t_etl_asset_ref WHERE consumer_revision_id=? ORDER BY ref_slot",
                (rows, index) -> new Object[]{rows.getString(1), rows.getString(2), rows.getLong(3),
                        rows.getString(4), rows.getString(5)}, owner.revisionId);
        for (Object[] ref : refs) {
            long resolved = assetId.equals(ref[1]) ? newVersion : ((Number) ref[2]).longValue();
            jdbc.update("INSERT INTO t_etl_asset_ref (consumer_revision_id,ref_slot,asset_id,"
                            + "resolved_asset_version_no,mode,request_id,created_at)"
                            + " VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                    newRevisionId, ref[0], ref[1], resolved, ref[3], ref[4]);
        }
        if (jdbc.update("UPDATE t_etl_consumer_head SET revision_id=?,revision=?,updated_at=CURRENT_TIMESTAMP"
                        + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=? AND revision=?",
                newRevisionId, owner.headRevision + 1L, owner.flowId, owner.flowVersionNo,
                owner.headRevision) != 1) {
            throw revisionConflict();
        }
    }

    private int activeIncomingRefs(String assetId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(DISTINCT ch.flow_id)"
                + " FROM t_etl_asset_ref r JOIN t_etl_consumer_head ch"
                + " ON ch.revision_id=r.consumer_revision_id"
                + " LEFT JOIN t_etl_flow_lifecycle_head lh ON lh.flow_id=ch.flow_id"
                + " WHERE r.asset_id=? AND COALESCE(lh.lifecycle_state,'ACTIVE')='ACTIVE'", Integer.class, assetId);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------------ validation / locks

    private List<RefSpec> normalizeRefs(List<RefSpec> refs) {
        if (refs == null || refs.isEmpty()) return new ArrayList<>();
        List<RefSpec> result = new ArrayList<>();
        Set<String> slots = new LinkedHashSet<>();
        for (RefSpec ref : refs) {
            if (ref == null || ref.refSlot == null || ref.refSlot.trim().isEmpty()
                    || ref.refSlot.length() > 64) {
                throw EtlAssetException.invalid("ETL_ASSET_INVALID_SLOT", "引用槽位必须是 1–64 个字符");
            }
            if (!slots.add(ref.refSlot)) {
                throw EtlAssetException.invalid("ETL_ASSET_DUPLICATE_SLOT", "引用槽位不能重复");
            }
            if (!IMMUTABLE.equals(ref.mode) && !LATEST.equals(ref.mode)) {
                throw EtlAssetException.invalid("ETL_ASSET_INVALID_MODE", "引用模式只能是 IMMUTABLE 或 LATEST");
            }
            if (IMMUTABLE.equals(ref.mode) && (ref.versionNo == null || ref.versionNo < 1L)) {
                throw EtlAssetException.invalid("ETL_ASSET_VERSION_REQUIRED", "IMMUTABLE 引用必须指定版本号");
            }
            if (!UUID_TEXT.matcher(ref.assetId == null ? "" : ref.assetId).matches()) {
                throw EtlAssetException.notFound();
            }
            result.add(ref);
        }
        result.sort((a, b) -> a.refSlot.compareTo(b.refSlot));
        return result;
    }

    private void validateRefs(FlowProject project, List<AssetRow> assets, List<RefSpec> refs) {
        for (RefSpec ref : refs) {
            AssetRow asset = byId(assets, ref.assetId);
            if (!PUBLISHED.equals(asset.lifecycleState)) {
                throw EtlAssetException.conflict("ETL_ASSET_NOT_PUBLISHED", "只能引用 PUBLISHED 状态的资产");
            }
            if (GLOBAL.equals(asset.scopeType) && project != null) {
                throw EtlAssetException.forbidden();
            }
            if (PROJECT.equals(asset.scopeType) && (project == null || asset.scopeId != project.projectId)) {
                ShareRow share = findShare(asset.scopeId, project == null ? 0L : project.projectId, asset.id);
                if (project == null || share == null || !"GRANTED".equals(share.state)) {
                    throw EtlAssetException.forbidden();
                }
            }
            if (IMMUTABLE.equals(ref.mode)) {
                Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_version"
                        + " WHERE asset_id=? AND version_no=?", Integer.class, ref.assetId, ref.versionNo);
                if (exists == null || exists != 1) throw EtlAssetException.notFound();
            }
        }
    }

    private void lockProjectRow(FlowProject project) {
        if (project == null) return;
        jdbc.queryForList("SELECT id FROM t_migration_project WHERE id=? AND deleted=0 FOR UPDATE",
                Long.class, project.projectId);
    }

    private List<AssetRow> lockAssets(Set<String> assetIds) {
        List<AssetRow> assets = new ArrayList<>();
        for (String id : assetIds) {
            List<AssetRow> rows = jdbc.query("SELECT id,scope_type,scope_id,name,kind,current_version_no,"
                            + "revision,lifecycle_state,archived_at,created_at,updated_at FROM t_etl_asset"
                            + " WHERE id=? FOR UPDATE", (rs, index) -> mapAsset(rs), id);
            if (rows.isEmpty()) throw EtlAssetException.notFound();
            assets.add(rows.get(0));
        }
        return assets;
    }

    private void lockShareHeads(FlowProject project, List<AssetRow> assets) {
        if (project == null) return;
        for (AssetRow asset : assets) {
            if (PROJECT.equals(asset.scopeType) && asset.scopeId != project.projectId) {
                findShareForUpdate(asset.scopeId, project.projectId, asset.id);
            }
        }
    }

    private AssetRow lockAsset(String assetId) {
        List<AssetRow> rows = jdbc.query("SELECT id,scope_type,scope_id,name,kind,current_version_no,revision,"
                        + "lifecycle_state,archived_at,created_at,updated_at FROM t_etl_asset"
                        + " WHERE id=? FOR UPDATE", (rs, index) -> mapAsset(rs), assetId);
        if (rows.isEmpty()) throw EtlAssetException.notFound();
        return rows.get(0);
    }

    private AssetRow requireAsset(String assetId) {
        List<AssetRow> rows = jdbc.query("SELECT id,scope_type,scope_id,name,kind,current_version_no,revision,"
                        + "lifecycle_state,archived_at,created_at,updated_at FROM t_etl_asset WHERE id=?",
                (rs, index) -> mapAsset(rs), assetId);
        if (rows.isEmpty()) throw EtlAssetException.notFound();
        return rows.get(0);
    }

    private AssetRow assetLockedRow(String id) {
        return requireAsset(id);
    }

    private ConsumerHead lockConsumerHead(String flowId, long flowVersionNo) {
        List<ConsumerHead> rows = jdbc.query("SELECT revision_id,revision FROM t_etl_consumer_head"
                        + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=? FOR UPDATE",
                (rs, index) -> {
                    ConsumerHead head = new ConsumerHead();
                    head.revisionId = rs.getString(1);
                    head.revision = rs.getLong(2);
                    return head;
                }, flowId, flowVersionNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ShareRow lockShare(long source, long target, String assetId) {
        List<ShareRow> rows = jdbc.query("SELECT state,revision FROM t_etl_asset_share_head"
                        + " WHERE source_project_id=? AND target_project_id=? AND asset_id=? FOR UPDATE",
                (rs, index) -> {
                    ShareRow share = new ShareRow();
                    share.state = rs.getString(1);
                    share.revision = rs.getLong(2);
                    return share;
                }, source, target, assetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ShareRow findShare(long source, long target, String assetId) {
        List<ShareRow> rows = jdbc.query("SELECT state,revision FROM t_etl_asset_share_head"
                        + " WHERE source_project_id=? AND target_project_id=? AND asset_id=?",
                (rs, index) -> {
                    ShareRow share = new ShareRow();
                    share.state = rs.getString(1);
                    share.revision = rs.getLong(2);
                    return share;
                }, source, target, assetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ShareRow findShareForUpdate(long source, long target, String assetId) {
        return lockShare(source, target, assetId);
    }

    // ------------------------------------------------------------------ helpers

    private long resolveScope(String scopeType, Long scopeId, Long actorId, String globalRole,
                              boolean write) {
        if (GLOBAL.equals(scopeType)) {
            if (!access.isAdmin(globalRole)) throw EtlAssetException.forbidden();
            return 0L;
        }
        if (!PROJECT.equals(scopeType) || scopeId == null || scopeId < 1L) {
            throw EtlAssetException.invalid("ETL_ASSET_INVALID_SCOPE", "作用域只能是 GLOBAL 或 PROJECT");
        }
        if (write) access.requireWrite(scopeId, actorId, globalRole);
        else access.requireRead(scopeId, actorId, globalRole);
        return scopeId;
    }

    private void requireAssetWrite(AssetRow asset, Long actorId, String globalRole) {
        if (GLOBAL.equals(asset.scopeType)) {
            if (!access.isAdmin(globalRole)) throw EtlAssetException.forbidden();
        } else {
            access.requireWrite(asset.scopeId, actorId, globalRole);
        }
    }

    private void requireAssetRead(AssetRow asset, Long actorId, String globalRole) {
        if (GLOBAL.equals(asset.scopeType)) {
            if (!access.isAdmin(globalRole)) throw EtlAssetException.forbidden();
        } else {
            access.requireRead(asset.scopeId, actorId, globalRole);
        }
    }

    private void appendVersion(AssetRow asset, long versionNo, String definitionJson, Long actorId) {
        jdbc.update("INSERT INTO t_etl_asset_version (asset_id,version_no,definition_json,definition_hash,"
                        + "created_by,created_at) VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)",
                asset.id, versionNo, definitionJson, sha256(definitionJson), actorId);
    }

    private long nextAssetVersion(String assetId) {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM t_etl_asset_version"
                + " WHERE asset_id=?", Long.class, assetId);
        return (max == null ? 0L : max) + 1L;
    }

    private long currentVersion(AssetRow asset) {
        if (asset.currentVersionNo == null || asset.currentVersionNo < 1L) {
            throw EtlAssetException.conflict("ETL_ASSET_NO_VERSION", "资产没有可用版本");
        }
        return asset.currentVersionNo;
    }

    private long nextConsumerRevisionNo(String flowId, long flowVersionNo) {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(revision_no),0) FROM t_etl_consumer_revision"
                + " WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=?", Long.class, flowId, flowVersionNo);
        return (max == null ? 0L : max) + 1L;
    }

    private Map<String, Object> definitionCopy(String flowId, long flowVersionNo) {
        Map<String, Object> definition = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT definition_json,definition_hash"
                + " FROM t_etl_consumer_revision WHERE owner_type='FLOW' AND flow_id=? AND flow_version_no=?"
                + " ORDER BY revision_no DESC LIMIT 1", flowId, flowVersionNo);
        if (rows.isEmpty()) {
            List<Map<String, Object>> flow = jdbc.queryForList("SELECT definition_json,definition_hash"
                    + " FROM t_etl_flow WHERE id=?", flowId);
            definition.put("json", flow.isEmpty() ? "{}" : pick(flow.get(0), "definition_json", "DEFINITION_JSON"));
            definition.put("hash", flow.isEmpty() ? sha256("{}") : pick(flow.get(0), "definition_hash", "DEFINITION_HASH"));
        } else {
            definition.put("json", pick(rows.get(0), "definition_json", "DEFINITION_JSON"));
            definition.put("hash", pick(rows.get(0), "definition_hash", "DEFINITION_HASH"));
        }
        return definition;
    }

    private FlowProject flowProject(String flowId) {
        List<FlowProject> rows = jdbc.query("SELECT project_id FROM t_etl_flow_project WHERE flow_id=?",
                (rs, index) -> {
                    FlowProject project = new FlowProject();
                    project.projectId = rs.getLong(1);
                    return project;
                }, flowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long flowProjectId(String flowId) {
        List<Long> rows = jdbc.queryForList("SELECT project_id FROM t_etl_flow_project WHERE flow_id=?",
                Long.class, flowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> replay(Long actorId, String operation, String key, String hash) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash,response_json FROM t_etl_request"
                        + " WHERE actor_id=? AND operation=? AND idempotency_key_hash=?",
                actorId, operation, sha256(key));
        if (rows.isEmpty()) return null;
        Object storedHash = pick(rows.get(0), "request_hash", "REQUEST_HASH");
        if (!hash.equals(storedHash)) {
            throw EtlAssetException.conflict("ETL_ASSET_IDEMPOTENCY_CONFLICT", "该幂等键已经用于不同的资产请求");
        }
        Object json = pick(rows.get(0), "response_json", "RESPONSE_JSON");
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.configure(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS, true);
            Map<String, Object> result = mapper.readValue((String) json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            result.put("replayed", true);
            return result;
        } catch (Exception invalid) {
            throw new IllegalStateException("stored asset request result is invalid", invalid);
        }
    }

    private void record(Long actorId, String operation, String key, String hash, Map<String, Object> reply) {
        String json;
        try {
            json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(reply);
        } catch (Exception failure) {
            throw new IllegalStateException("asset response serialization failed", failure);
        }
        jdbc.update("INSERT INTO t_etl_request (id,actor_id,operation,idempotency_key_hash,request_hash,"
                        + "response_json,create_time) VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                UUID.randomUUID().toString(), actorId, operation, sha256(key), hash, json);
    }

    private void appendAudit(Long actorId, String action, String targetId, String name,
                             String scopeType, long scopeId, Long versionNo) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", name);
        detail.put("scopeType", scopeType);
        detail.put("scopeId", scopeId);
        if (versionNo != null) detail.put("versionNo", versionNo);
        audit.append(actorId, action, "ASSET", targetId, detail);
    }

    private void appendFlowAudit(Long actorId, String action, String flowId, String detailName,
                                 String scopeType, long scopeId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", detailName);
        detail.put("scopeType", scopeType);
        detail.put("scopeId", scopeId);
        audit.append(actorId, action, "FLOW", flowId, detail);
    }

    private Map<String, Object> assetView(AssetRow asset, boolean detail) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("assetId", asset.id);
        view.put("scopeType", asset.scopeType);
        view.put("scopeId", asset.scopeId);
        view.put("name", asset.name);
        view.put("kind", asset.kind);
        view.put("currentVersionNo", asset.currentVersionNo);
        view.put("revision", asset.revision);
        view.put("lifecycleState", asset.lifecycleState);
        view.put("archivedAt", asset.archivedAt);
        view.put("createdAt", asset.createdAt);
        view.put("updatedAt", asset.updatedAt);
        if (detail) {
            List<Map<String, Object>> versions = jdbc.queryForList("SELECT version_no,definition_hash"
                    + " FROM t_etl_asset_version WHERE asset_id=? ORDER BY version_no", asset.id);
            view.put("versions", versions);
        }
        return view;
    }

    private static AssetRow mapAsset(java.sql.ResultSet rows) throws java.sql.SQLException {
        AssetRow asset = new AssetRow();
        asset.id = rows.getString(1);
        asset.scopeType = rows.getString(2);
        asset.scopeId = rows.getLong(3);
        asset.name = rows.getString(4);
        asset.kind = rows.getString(5);
        long version = rows.getLong(6);
        asset.currentVersionNo = rows.wasNull() ? null : version;
        asset.revision = rows.getLong(7);
        asset.lifecycleState = rows.getString(8);
        asset.archivedAt = rows.getTimestamp(9);
        asset.createdAt = rows.getTimestamp(10);
        asset.updatedAt = rows.getTimestamp(11);
        return asset;
    }

    private static AssetRow byId(List<AssetRow> assets, String id) {
        for (AssetRow asset : assets) if (asset.id.equals(id)) return asset;
        throw EtlAssetException.notFound();
    }

    private static String refsCanonical(List<RefSpec> refs) {
        StringBuilder out = new StringBuilder();
        for (RefSpec ref : refs) {
            out.append(ref.refSlot).append('|').append(ref.assetId).append('|').append(ref.mode)
                    .append('|').append(ref.versionNo).append('\n');
        }
        return out.toString();
    }

    private static void requireText(String value, String name, int max) {
        if (value == null || value.trim().isEmpty() || value.length() > max) {
            throw EtlAssetException.invalid("ETL_ASSET_INVALID_" + name.toUpperCase(),
                    name + " 必须是 1–" + max + " 个字符");
        }
    }

    private static void requireDefinition(String definitionJson) {
        requireText(definitionJson, "definition", 1_000_000);
    }

    private static void requireRevision(Long revision) {
        if (revision == null || revision < 1L) {
            throw EtlAssetException.invalid("ETL_ASSET_REVISION_REQUIRED", "缺少有效的 expectedRevision");
        }
    }

    private static void requireKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw EtlAssetException.invalid("ETL_ASSET_INVALID_IDEMPOTENCY_KEY",
                    "缺少有效的 Idempotency-Key（16–64 位字母、数字、下划线或连字符）");
        }
    }

    private static void requireUuid(String id) {
        if (id == null || !UUID_TEXT.matcher(id).matches()) throw EtlAssetException.notFound();
    }

    static String normalizeName(String name) {
        if (name == null) throw EtlAssetException.invalid("ETL_ASSET_NAME_REQUIRED", "资产名称不能为空");
        String normalized = Normalizer.normalize(name.trim(), Normalizer.Form.NFC);
        int bytes = normalized.getBytes(StandardCharsets.UTF_8).length;
        if (normalized.isEmpty() || bytes > 128) {
            throw EtlAssetException.invalid("ETL_ASSET_NAME_INVALID", "资产名称必须是 1–128 个 UTF-8 字节");
        }
        return normalized;
    }

    private static EtlAssetException revisionConflict() {
        return EtlAssetException.conflict("ETL_ASSET_REVISION_CONFLICT", "资产已被修改，请刷新后重试");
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

    private static Object pick(Map<String, Object> row, String... names) {
        for (String name : names) if (row.containsKey(name)) return row.get(name);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            for (String name : names) if (entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
        }
        return null;
    }

    private static final class AssetRow {
        String id;
        String scopeType;
        long scopeId;
        String name;
        String kind;
        Long currentVersionNo;
        long revision;
        String lifecycleState;
        java.sql.Timestamp archivedAt;
        java.sql.Timestamp createdAt;
        java.sql.Timestamp updatedAt;
    }

    private static final class ShareRow {
        String state;
        long revision;
    }

    private static final class ConsumerHead {
        String revisionId;
        long revision;
    }

    private static final class FlowProject {
        long projectId;

        FlowProject() {
        }

        FlowProject(long projectId) {
            this.projectId = projectId;
        }
    }

    private static final class FlowLifecycle {
        String state;
        long revision;
    }
}
