package com.sqlmanager.service;

import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.entity.ProjectMember;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Member administration for EXP-15A.
 *
 * <p>Each write is one management transaction: lock the project row (the serialization point),
 * replay or record the idempotency key, enforce the last-OWNER rule, apply the revision CAS and
 * acknowledge the recorded result. A retry with the same key and payload returns the recorded
 * result instead of applying the change twice.
 */
@Service
public class ProjectMemberService {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private static final Set<String> ROLES = new HashSet<>(
            Arrays.asList(ProjectMember.OWNER, ProjectMember.EDITOR, ProjectMember.VIEWER));
    private static final String COLUMNS = "id,project_id,user_id,role,revision,deleted";

    private final ProjectAccessService access;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ProjectMemberService(ProjectAccessService access, JdbcTemplate jdbc,
                                PlatformTransactionManager manager) {
        this.access = access;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public List<Map<String, Object>> list(Long projectId, Long actorId, String globalRole) {
        access.requireRead(projectId, actorId, globalRole);
        List<Map<String, Object>> result = new ArrayList<>();
        for (ProjectMember member : jdbc.query("SELECT " + COLUMNS + " FROM t_project_member"
                + " WHERE project_id=? AND deleted=0 ORDER BY id",
                ProjectAccessService.MEMBER_VIEW, projectId)) {
            result.add(view(member));
        }
        return result;
    }

    /** Add a member, or update an existing one when {@code expectedRevision} matches. */
    public Map<String, Object> upsert(Long projectId, Long actorId, String globalRole, String key,
                                      Long targetUserId, String targetRole, Long expectedRevision) {
        access.requireOwner(projectId, actorId, globalRole);
        requireKey(key);
        requireRole(targetRole);
        if (targetUserId == null || targetUserId <= 0L) {
            throw ProjectAccessException.invalid("project.member.invalidUser", "请选择有效的成员用户");
        }
        String hash = hash("UPSERT", String.valueOf(projectId), String.valueOf(targetUserId), targetRole,
                String.valueOf(expectedRevision));
        try {
            return transaction.execute(status -> {
                lockProject(projectId);
                Map<String, Object> replay = replay(projectId, actorId, key, hash);
                if (replay != null) return replay;
                record(projectId, actorId, key, hash);
                ProjectMember existing = anyMember(projectId, targetUserId);
                Long memberId;
                long revision;
                if (existing == null) {
                    if (expectedRevision != null) throw revisionConflict();
                    memberId = insert(projectId, targetUserId, targetRole, actorId,
                            LocalDateTime.now(), LocalDateTime.now());
                    revision = 1L;
                } else if (Integer.valueOf(1).equals(existing.getDeleted())) {
                    if (expectedRevision != null && !Objects.equals(expectedRevision, existing.getRevision())) {
                        throw revisionConflict();
                    }
                    revision = existing.getRevision() == null ? 2L : existing.getRevision() + 1L;
                    if (jdbc.update("UPDATE t_project_member SET role=?, revision=?, update_by=?,"
                                    + " update_time=CURRENT_TIMESTAMP, deleted=0 WHERE id=? AND project_id=?",
                            targetRole, revision, actorId, existing.getId(), projectId) != 1) {
                        throw revisionConflict();
                    }
                    memberId = existing.getId();
                } else {
                    if (!Objects.equals(existing.getRevision(), expectedRevision)) throw revisionConflict();
                    if (ProjectMember.OWNER.equals(existing.getRole()) && !ProjectMember.OWNER.equals(targetRole)) {
                        requireAnotherOwner(projectId);
                    }
                    revision = expectedRevision + 1L;
                    if (jdbc.update("UPDATE t_project_member SET role=?, revision=?, update_by=?,"
                                    + " update_time=CURRENT_TIMESTAMP WHERE id=? AND project_id=?"
                                    + " AND revision=? AND deleted=0",
                            targetRole, revision, actorId, existing.getId(), projectId,
                            expectedRevision) != 1) {
                        throw revisionConflict();
                    }
                    memberId = existing.getId();
                }
                Map<String, Object> reply = result(memberId, targetUserId, targetRole, revision, false);
                acknowledge(projectId, actorId, key, hash, reply);
                return reply;
            });
        } catch (DuplicateKeyException concurrent) {
            Map<String, Object> replay = replay(projectId, actorId, key, hash);
            if (replay != null) return replay;
            throw ProjectAccessException.conflict("project.member.requestPending",
                    "成员变更正在处理中，请使用相同幂等键重试");
        }
    }

    public Map<String, Object> changeRole(Long projectId, Long actorId, String globalRole, String key,
                                          Long memberId, String targetRole, Long expectedRevision) {
        access.requireOwner(projectId, actorId, globalRole);
        requireKey(key);
        requireRole(targetRole);
        requireRevision(expectedRevision);
        String hash = hash("ROLE", String.valueOf(projectId), String.valueOf(memberId), targetRole,
                String.valueOf(expectedRevision));
        return transaction.execute(status -> {
            lockProject(projectId);
            Map<String, Object> replay = replay(projectId, actorId, key, hash);
            if (replay != null) return replay;
            record(projectId, actorId, key, hash);
            ProjectMember member = requireMember(projectId, memberId);
            if (ProjectMember.OWNER.equals(member.getRole()) && !ProjectMember.OWNER.equals(targetRole)) {
                requireAnotherOwner(projectId);
            }
            long revision = expectedRevision + 1L;
            if (jdbc.update("UPDATE t_project_member SET role=?, revision=?, update_by=?,"
                            + " update_time=CURRENT_TIMESTAMP WHERE id=? AND project_id=?"
                            + " AND revision=? AND deleted=0",
                    targetRole, revision, actorId, memberId, projectId, expectedRevision) != 1) {
                throw revisionConflict();
            }
            Map<String, Object> reply = result(memberId, member.getUserId(), targetRole, revision, false);
            acknowledge(projectId, actorId, key, hash, reply);
            return reply;
        });
    }

    public Map<String, Object> remove(Long projectId, Long actorId, String globalRole, String key,
                                      Long memberId, Long expectedRevision) {
        access.requireOwner(projectId, actorId, globalRole);
        requireKey(key);
        requireRevision(expectedRevision);
        String hash = hash("REMOVE", String.valueOf(projectId), String.valueOf(memberId),
                String.valueOf(expectedRevision));
        return transaction.execute(status -> {
            lockProject(projectId);
            Map<String, Object> replay = replay(projectId, actorId, key, hash);
            if (replay != null) return replay;
            record(projectId, actorId, key, hash);
            ProjectMember member = requireMember(projectId, memberId);
            if (ProjectMember.OWNER.equals(member.getRole())) requireAnotherOwner(projectId);
            long revision = expectedRevision + 1L;
            if (jdbc.update("UPDATE t_project_member SET deleted=1, revision=?, update_by=?,"
                            + " update_time=CURRENT_TIMESTAMP WHERE id=? AND project_id=?"
                            + " AND revision=? AND deleted=0",
                    revision, actorId, memberId, projectId, expectedRevision) != 1) {
                throw revisionConflict();
            }
            Map<String, Object> reply = result(memberId, member.getUserId(), member.getRole(), revision, false);
            reply.put("removed", true);
            acknowledge(projectId, actorId, key, hash, reply);
            return reply;
        });
    }

    /** Used by the creation flow: the creator becomes the initial OWNER inside its transaction. */
    public long insertInitialOwner(Long projectId, Long userId, LocalDateTime createTime, LocalDateTime updateTime) {
        return insert(projectId, userId, ProjectMember.OWNER, userId, createTime, updateTime);
    }

    // ------------------------------------------------------------------ internals

    private void lockProject(Long projectId) {
        List<Long> locked = jdbc.queryForList(
                "SELECT id FROM t_migration_project WHERE id=? AND deleted=0 FOR UPDATE", Long.class, projectId);
        if (locked.isEmpty()) throw ProjectAccessException.notFound();
    }

    private ProjectMember requireMember(Long projectId, Long memberId) {
        if (memberId == null) {
            throw new ProjectAccessException(404, "project.memberNotFound", "项目成员不存在");
        }
        List<ProjectMember> rows = jdbc.query("SELECT " + COLUMNS + " FROM t_project_member WHERE id=?",
                ProjectAccessService.MEMBER_VIEW, memberId);
        // A member id from another project is indistinguishable from a missing one.
        if (rows.isEmpty() || !Objects.equals(projectId, rows.get(0).getProjectId())
                || Integer.valueOf(1).equals(rows.get(0).getDeleted())) {
            throw new ProjectAccessException(404, "project.memberNotFound", "项目成员不存在");
        }
        return rows.get(0);
    }

    private ProjectMember anyMember(Long projectId, Long userId) {
        List<ProjectMember> rows = jdbc.query("SELECT " + COLUMNS + " FROM t_project_member"
                + " WHERE project_id=? AND user_id=?", ProjectAccessService.MEMBER_VIEW, projectId, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long insert(Long projectId, Long userId, String role, Long actorId,
                        LocalDateTime createTime, LocalDateTime updateTime) {
        if (jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,"
                        + "create_time,update_time,deleted) VALUES(?,?,?,1,?,?,?,?,0)",
                projectId, userId, role, actorId, actorId, createTime, updateTime) != 1) {
            throw new IllegalStateException("Member insertion not confirmed");
        }
        Long id = jdbc.queryForObject("SELECT id FROM t_project_member WHERE project_id=? AND user_id=?",
                Long.class, projectId, userId);
        if (id == null) throw new IllegalStateException("Member insertion not visible");
        return id;
    }

    private void requireAnotherOwner(Long projectId) {
        Integer owners = jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member"
                + " WHERE project_id=? AND role='OWNER' AND deleted=0", Integer.class, projectId);
        if (owners == null || owners <= 1) {
            throw ProjectAccessException.conflict("project.member.lastOwner",
                    "项目必须保留至少一名 OWNER，不能移除或降级最后一名 OWNER");
        }
    }

    private Map<String, Object> replay(Long projectId, Long actorId, String key, String hash) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash, result_json FROM"
                + " t_project_member_request WHERE project_id=? AND actor_id=? AND idempotency_key=?",
                projectId, actorId, key);
        if (rows.isEmpty()) return null;
        Object storedHash = pick(rows.get(0), "request_hash", "REQUEST_HASH");
        if (!hash.equals(storedHash)) {
            throw ProjectAccessException.conflict("project.member.idempotencyConflict",
                    "该幂等键已经用于不同的成员变更");
        }
        Object rawJson = pick(rows.get(0), "result_json", "RESULT_JSON");
        if (!(rawJson instanceof String) || ((String) rawJson).trim().isEmpty()) {
            throw ProjectAccessException.conflict("project.member.requestPending",
                    "该幂等键的变更尚未确认完成，请使用相同幂等键重试");
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.configure(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS, true);
            Map<String, Object> result = mapper.readValue(
                    (String) rawJson, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            result.put("replayed", true);
            return result;
        } catch (Exception invalid) {
            throw new IllegalStateException("Stored member request result is invalid", invalid);
        }
    }

    private static Object pick(Map<String, Object> row, String... names) {
        for (String name : names) {
            if (row.containsKey(name)) return row.get(name);
        }
        return null;
    }

    private void record(Long projectId, Long actorId, String key, String hash) {
        if (jdbc.update("INSERT INTO t_project_member_request(project_id,actor_id,idempotency_key,request_hash,"
                + "create_time) VALUES(?,?,?,?,CURRENT_TIMESTAMP)", projectId, actorId, key, hash) != 1) {
            throw new IllegalStateException("Member request record not confirmed");
        }
    }

    private void acknowledge(Long projectId, Long actorId, String key, String hash, Map<String, Object> reply) {
        String resultJson;
        try {
            resultJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(reply);
        } catch (Exception failure) {
            throw new IllegalStateException("Member request result serialization failed", failure);
        }
        if (jdbc.update("UPDATE t_project_member_request SET member_id=?, result_revision=?, result_json=?"
                        + " WHERE project_id=? AND actor_id=? AND idempotency_key=? AND request_hash=?",
                reply.get("memberId"), reply.get("revision"), resultJson, projectId, actorId, key, hash) != 1) {
            throw new IllegalStateException("Member request acknowledgement not confirmed");
        }
    }

    private Map<String, Object> view(ProjectMember member) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("memberId", member.getId());
        view.put("userId", member.getUserId());
        view.put("role", member.getRole());
        view.put("revision", member.getRevision());
        return view;
    }

    private Map<String, Object> result(Long memberId, Long userId, String role, long revision, boolean replayed) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("memberId", memberId);
        result.put("userId", userId);
        result.put("role", role);
        result.put("revision", revision);
        result.put("replayed", replayed);
        return result;
    }

    private void requireKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw ProjectAccessException.invalid("project.member.invalidIdempotencyKey",
                    "缺少有效的 Idempotency-Key（16–64 位字母、数字、下划线或连字符）");
        }
    }

    private void requireRole(String role) {
        if (!ROLES.contains(role)) {
            throw ProjectAccessException.invalid("project.member.invalidRole", "成员角色只能是 OWNER、EDITOR 或 VIEWER");
        }
    }

    private void requireRevision(Long revision) {
        if (revision == null || revision < 1L) {
            throw ProjectAccessException.invalid("project.member.revisionRequired", "缺少有效的 expectedRevision");
        }
    }

    private static ProjectAccessException revisionConflict() {
        return ProjectAccessException.conflict("project.member.revisionConflict",
                "成员信息已被修改，请刷新后重试");
    }

    private static String hash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(String.join("|", parts).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte value : bytes) hex.append(String.format("%02x", value & 255));
            return hex.toString();
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
