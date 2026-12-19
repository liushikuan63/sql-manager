package com.sqlmanager.service;

import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.entity.ProjectMember;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/**
 * Single decision point for project-scoped authorization (EXP-15A).
 *
 * <p>Every check re-reads the current membership row, so revoking a member takes effect on the next
 * request without relying on a JWT claim or a cache. Rules frozen by the 15A contract:
 * <ul>
 *   <li>ADMIN may act across existing projects (still 404 for a missing project).</li>
 *   <li>DBA gets no automatic membership: it is evaluated as a member only.</li>
 *   <li>A global VIEWER may never write, even when its project role is OWNER.</li>
 *   <li>Non-member / missing project / cross-project id all return the same 404.</li>
 * </ul>
 */
@Service
public class ProjectAccessService {

    public static final String ADMIN = "ADMIN";
    public static final String DBA = "DBA";
    public static final String GLOBAL_VIEWER = "VIEWER";

    static final RowMapper<ProjectMember> MEMBER_VIEW = (rows, index) -> {
        ProjectMember member = new ProjectMember();
        member.setId(rows.getLong("id"));
        member.setProjectId(rows.getLong("project_id"));
        member.setUserId(rows.getLong("user_id"));
        member.setRole(rows.getString("role"));
        member.setRevision(rows.getLong("revision"));
        member.setDeleted(rows.getInt("deleted"));
        return member;
    };

    private final JdbcTemplate jdbc;

    public ProjectAccessService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isAdmin(String globalRole) {
        return ADMIN.equals(globalRole);
    }

    public boolean isOperator(String globalRole) {
        return ADMIN.equals(globalRole) || DBA.equals(globalRole);
    }

    /** ADMIN/DBA only, for routes that are not bound to an existing project. */
    public void requireOperator(String globalRole) {
        if (!isOperator(globalRole)) throw ProjectAccessException.forbidden();
    }

    /** Global collections and GLOBAL alert resources require the global administrator. */
    public void requireAdmin(String globalRole) {
        if (!isAdmin(globalRole)) throw ProjectAccessException.forbidden();
    }

    /** Read access: ADMIN or any active member (OWNER/EDITOR/VIEWER). */
    public ProjectMember requireRead(Long projectId, Long userId, String globalRole) {
        requireActiveProject(projectId);
        if (isAdmin(globalRole)) return null;
        return activeMember(projectId, userId);
    }

    /** Write access: never a global VIEWER; ADMIN, or an OWNER/EDITOR member. */
    public ProjectMember requireWrite(Long projectId, Long userId, String globalRole) {
        requireActiveProject(projectId);
        if (isAdmin(globalRole)) return null;
        ProjectMember member = activeMember(projectId, userId);
        if (GLOBAL_VIEWER.equals(globalRole)) throw ProjectAccessException.forbidden();
        if (ProjectMember.OWNER.equals(member.getRole()) || ProjectMember.EDITOR.equals(member.getRole())) {
            return member;
        }
        throw ProjectAccessException.forbidden();
    }

    /** Membership administration: ADMIN or an OWNER member. */
    public ProjectMember requireOwner(Long projectId, Long userId, String globalRole) {
        requireActiveProject(projectId);
        if (isAdmin(globalRole)) return null;
        ProjectMember member = activeMember(projectId, userId);
        if (GLOBAL_VIEWER.equals(globalRole)) throw ProjectAccessException.forbidden();
        if (ProjectMember.OWNER.equals(member.getRole())) return member;
        throw ProjectAccessException.forbidden();
    }

    /** Authorize a batch of task ids through a minimal ownership lookup before task details are loaded. */
    public void requireTaskBatch(java.util.Collection<Long> taskIds, Long userId, String globalRole,
                                 boolean ownerOnly) {
        if (taskIds == null || taskIds.isEmpty()) return;
        if (isAdmin(globalRole)) return;
        if (GLOBAL_VIEWER.equals(globalRole)) throw ProjectAccessException.forbidden();
        java.util.List<Long> projects = jdbc.queryForList("SELECT project_id FROM t_migration_task"
                + " WHERE id IN (" + taskIds.stream().distinct().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(",")) + ") AND deleted=0", Long.class);
        if (projects.size() != taskIds.stream().distinct().count()) throw ProjectAccessException.notFound();
        for (Long projectId : projects) {
            if (ownerOnly) requireOwner(projectId, userId, globalRole);
            else requireWrite(projectId, userId, globalRole);
        }
    }

    /**
     * Resolve the one project scope that owns every requested datasource and is readable by caller.
     * A body-supplied project id is never used to create this relationship.
     */
    public Long resolveReadableProjectForDataSources(java.util.Collection<Long> datasourceIds,
                                                      Long userId, String globalRole) {
        if (datasourceIds == null || datasourceIds.isEmpty()) return null;
        java.util.Set<Long> requested = new java.util.LinkedHashSet<>(datasourceIds);
        if (requested.contains(null) || requested.stream().anyMatch(id -> id <= 0L)) {
            throw ProjectAccessException.notFound();
        }
        String marks = requested.stream().map(id -> "?").collect(java.util.stream.Collectors.joining(","));
        java.util.List<Object> args = new java.util.ArrayList<>(requested);
        args.addAll(requested);
        java.util.List<Long> candidates = jdbc.queryForList(
                "SELECT DISTINCT id FROM t_migration_project WHERE deleted=0 AND "
                        + "(src_source_id IN (" + marks + ") OR dest_source_id IN (" + marks + ")) ORDER BY id",
                Long.class, args.toArray());
        boolean anyReferenced = false;
        if (candidates.isEmpty()) {
            requireOperator(globalRole);
            return null;
        }
        for (Long candidate : candidates) {
            long[] pair = jdbc.query("SELECT src_source_id,dest_source_id FROM t_migration_project"
                            + " WHERE id=? AND deleted=0",
                    rows -> rows.next() ? new long[]{rows.getLong(1), rows.getLong(2)} : null, candidate);
            if (pair == null) continue;
            java.util.Set<Long> owned = new java.util.HashSet<>(java.util.Arrays.asList(pair[0], pair[1]));
            if (requested.stream().anyMatch(owned::contains)) anyReferenced = true;
            if (!owned.containsAll(requested)) continue;
            try {
                requireRead(candidate, userId, globalRole);
                return candidate;
            } catch (ProjectAccessException denied) {
                // Try other projects referencing the same datasource pair. Never infer access from
                // datasource identity alone when the caller has no readable project membership.
            }
        }
        if (anyReferenced) throw ProjectAccessException.notFound();
        requireOperator(globalRole);
        return null;
    }

    /**
     * Require every referenced datasource to belong to this active project.
     */
    public ProjectMember requireDataSourcesInProject(Long projectId, java.util.Collection<Long> datasourceIds,
                                                     Long userId, String globalRole) {
        ProjectMember membership = requireRead(projectId, userId, globalRole);
        if (datasourceIds == null || datasourceIds.isEmpty()) return membership;
        long[] pair = jdbc.query("SELECT src_source_id, dest_source_id FROM t_migration_project"
                        + " WHERE id=? AND deleted=0",
                rows -> {
                    if (!rows.next()) throw ProjectAccessException.notFound();
                    return new long[]{rows.getLong(1), rows.getLong(2)};
                }, projectId);
        java.util.Set<Long> allowed = new java.util.HashSet<>(java.util.Arrays.asList(pair[0], pair[1]));
        if (!allowed.containsAll(datasourceIds)) throw ProjectAccessException.notFound();
        return membership;
    }


    /** True when the current identity may see the project's full (non-minimal) representation. */
    public boolean seesFullDetail(Long projectId, Long userId, String globalRole) {
        if (GLOBAL_VIEWER.equals(globalRole)) return false;
        if (isAdmin(globalRole)) return true;
        ProjectMember member = member(projectId, userId);
        return member != null && !ProjectMember.VIEWER.equals(member.getRole());
    }

    /** Client-supplied project ids must never identify another tenant's project. */
    public void requireActiveProject(Long projectId) {
        if (projectId == null || projectId <= 0L || !exists(projectId)) {
            throw ProjectAccessException.notFound();
        }
    }

    public boolean exists(Long projectId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_migration_project WHERE id=? AND deleted=0", Integer.class, projectId);
        return count != null && count > 0;
    }

    public ProjectMember member(Long projectId, Long userId) {
        if (projectId == null || userId == null) return null;
        return jdbc.query("SELECT id,project_id,user_id,role,revision,deleted FROM t_project_member"
                + " WHERE project_id=? AND user_id=? AND deleted=0", MEMBER_VIEW, projectId, userId).stream()
                .findFirst().orElse(null);
    }

    private ProjectMember activeMember(Long projectId, Long userId) {
        ProjectMember member = member(projectId, userId);
        if (member == null) throw ProjectAccessException.notFound();
        return member;
    }
}
