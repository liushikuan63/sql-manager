package com.sqlmanager.service;

import com.sqlmanager.common.security.ProjectAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * Binds a preflight request to the caller's authority (EXP-15A).
 *
 * <p>{@code projectId == null} is a new-project draft and is restricted to ADMIN/DBA.
 * {@code projectId != null} first authorizes the caller against the current membership row and then
 * requires the requested source pair to equal the pair already frozen on the project. The database
 * pair — never the request — is what the preflight later connects with.
 */
@Service
public class MigrationProjectScope {

    private final ProjectAccessService access;
    private final JdbcTemplate jdbc;

    public MigrationProjectScope(ProjectAccessService access, JdbcTemplate jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    /** @return the bound project id, or {@code null} for an authorized new-project draft. */
    public Long bind(MigrationConfiguration configuration, Long userId, String globalRole) {
        if (configuration == null) {
            throw MigrationPreflightService.problem(400, "m3.invalidConfiguration", "迁移配置不能为空");
        }
        Long projectId = configuration.getProjectId();
        if (projectId == null) {
            access.requireOperator(globalRole);
            return null;
        }
        access.requireWrite(projectId, userId, globalRole);
        long[] bound = boundSources(projectId);
        MigrationConfiguration.Project requested = configuration.getProject();
        if (requested == null || !Objects.equals(requested.getSrcSourceId(), bound[0])
                || !Objects.equals(requested.getDestSourceId(), bound[1])) {
            // Same shape as a missing project: the caller cannot use the request to probe bindings.
            throw ProjectAccessException.notFound();
        }
        // Downstream preflight must receive only the DB-bound pair, never caller-supplied IDs.
        requested.setSrcSourceId(bound[0]);
        requested.setDestSourceId(bound[1]);
        return projectId;
    }

    /** The immutable source pair of an existing project, read after authorization. */
    public long[] boundSources(Long projectId) {
        List<long[]> rows = jdbc.query("SELECT src_source_id, dest_source_id FROM t_migration_project"
                        + " WHERE id=? AND deleted=0",
                (row, index) -> new long[]{row.getLong(1), row.getLong(2)}, projectId);
        if (rows.isEmpty()) throw ProjectAccessException.notFound();
        return rows.get(0);
    }
}
