package com.sqlmanager.service;

import com.sqlmanager.common.security.ProjectAccessException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EXP-15A ACL matrix: role precedence, revocation, last-OWNER protection, revision CAS and
 * idempotent replay. Everything runs against the real H2 schema, not mocks.
 */
class ProjectMemberAclTest {

    private static final String KEY_A = "idem-key-aaaaaaaaaaaa";
    private static final String KEY_B = "idem-key-bbbbbbbbbbbb";

    private JdbcTemplate jdbc;
    private ProjectAccessService access;
    private ProjectMemberService members;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:acl-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        access = new ProjectAccessService(jdbc);
        members = new ProjectMemberService(access, jdbc, new DataSourceTransactionManager(dataSource));

        user(1L, "admin", "ADMIN");
        user(2L, "dba", "DBA");
        user(3L, "viewer", "VIEWER");
        user(4L, "owner-viewer", "VIEWER");
        user(5L, "editor-viewer", "VIEWER");
        user(6L, "outsider", "VIEWER");
        project(1L, "alpha", 4L);
        project(2L, "beta", 6L);
        member(1L, 4L, "OWNER");
        member(2L, 6L, "OWNER");
    }

    @Test
    void globalViewerNeverWritesEvenAsProjectOwner() {
        assertEquals(403, assertThrows(ProjectAccessException.class,
                () -> access.requireWrite(1L, 4L, "VIEWER")).getStatus());
        assertEquals(403, assertThrows(ProjectAccessException.class,
                () -> access.requireOwner(1L, 4L, "VIEWER")).getStatus());
        // Reading is allowed: it is an active member.
        access.requireRead(1L, 4L, "VIEWER");
    }

    @Test
    void dbaGetsNoAutomaticMembershipAndMissingProjectLooksTheSame() {
        assertEquals(404, assertThrows(ProjectAccessException.class,
                () -> access.requireRead(1L, 2L, "DBA")).getStatus());
        assertEquals(404, assertThrows(ProjectAccessException.class,
                () -> access.requireRead(999L, 1L, "ADMIN")).getStatus());
        // ADMIN may cross projects; a non-member outsider may not.
        access.requireWrite(1L, 1L, "ADMIN");
        assertEquals(404, assertThrows(ProjectAccessException.class,
                () -> access.requireRead(1L, 6L, "VIEWER")).getStatus());
    }

    @Test
    void revocationTakesEffectOnTheNextRequest() {
        member(1L, 5L, "VIEWER");
        access.requireRead(1L, 5L, "VIEWER");
        jdbc.update("UPDATE t_project_member SET deleted=1 WHERE project_id=1 AND user_id=5");
        assertEquals(404, assertThrows(ProjectAccessException.class,
                () -> access.requireRead(1L, 5L, "VIEWER")).getStatus());
    }

    @Test
    void lastOwnerCannotBeRemovedOrDemoted() {
        long ownerId = jdbc.queryForObject(
                "SELECT id FROM t_project_member WHERE project_id=1 AND user_id=4", Long.class);

        assertEquals("project.member.lastOwner", assertThrows(ProjectAccessException.class,
                () -> members.remove(1L, 1L, "ADMIN", KEY_A, ownerId, 1L)).getMessageKey());
        assertEquals("project.member.lastOwner", assertThrows(ProjectAccessException.class,
                () -> members.changeRole(1L, 1L, "ADMIN", KEY_B, ownerId, "VIEWER", 1L)).getMessageKey());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member_request", Integer.class), "a refused change records nothing");
    }

    @Test
    void secondOwnerAllowsDemotingTheFirst() {
        Map<String, Object> added = members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "OWNER", null);
        assertEquals("OWNER", added.get("role"));
        long firstOwner = jdbc.queryForObject(
                "SELECT id FROM t_project_member WHERE project_id=1 AND user_id=4", Long.class);

        Map<String, Object> changed = members.changeRole(1L, 1L, "ADMIN", KEY_B, firstOwner, "EDITOR", 1L);

        assertEquals("EDITOR", changed.get("role"));
        assertEquals(2L, changed.get("revision"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member WHERE project_id=1 AND role='OWNER' AND deleted=0", Integer.class));
    }

    @Test
    void replayWithTheSameKeyReturnsTheRecordedResultWithoutASecondChange() {
        Map<String, Object> first = members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "EDITOR", null);
        Map<String, Object> replay = members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "EDITOR", null);

        assertEquals(first.get("memberId"), replay.get("memberId"));
        assertEquals(first.get("revision"), replay.get("revision"));
        assertEquals(Boolean.TRUE, replay.get("replayed"));
        assertEquals("EDITOR", replay.get("role"));
        assertEquals(5L, ((Number) replay.get("userId")).longValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member WHERE project_id=1 AND user_id=5",
                Integer.class));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT revision FROM t_project_member WHERE project_id=1 AND user_id=5", Long.class));
    }

    @Test
    void reusingAKeyForADifferentPayloadConflicts() {
        members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "EDITOR", null);

        assertEquals("project.member.idempotencyConflict", assertThrows(ProjectAccessException.class,
                () -> members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "VIEWER", null)).getMessageKey());
    }

    @Test
    void staleRevisionIsRefused() {
        Map<String, Object> added = members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "EDITOR", null);
        long memberId = ((Number) added.get("memberId")).longValue();

        assertEquals("project.member.revisionConflict", assertThrows(ProjectAccessException.class,
                () -> members.changeRole(1L, 1L, "ADMIN", KEY_B, memberId, "VIEWER", 99L)).getMessageKey());
    }

    @Test
    void crossProjectMemberIdIsNotProbeable() {
        long betaOwner = jdbc.queryForObject(
                "SELECT id FROM t_project_member WHERE project_id=2 AND user_id=6", Long.class);

        assertEquals(404, assertThrows(ProjectAccessException.class,
                () -> members.changeRole(1L, 1L, "ADMIN", KEY_A, betaOwner, "VIEWER", 1L)).getStatus());
    }

    @Test
    void removedMemberIsReactivatedInsteadOfDuplicated() {
        long memberId = ((Number) members.upsert(1L, 1L, "ADMIN", KEY_A, 5L, "EDITOR", null).get("memberId")).longValue();
        members.remove(1L, 1L, "ADMIN", KEY_B, memberId, 1L);
        assertEquals(1, jdbc.queryForObject(
                "SELECT deleted FROM t_project_member WHERE id=?", Integer.class, memberId));

        Map<String, Object> again = members.upsert(1L, 1L, "ADMIN", "idem-key-cccccccccccc", 5L, "VIEWER", 2L);

        assertEquals(memberId, again.get("memberId"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_project_member WHERE project_id=1 AND user_id=5", Integer.class));
        assertEquals(3L, ((Number) again.get("revision")).longValue());
        assertEquals(0, jdbc.queryForObject("SELECT deleted FROM t_project_member WHERE id=?", Integer.class, memberId));
        assertNotEquals("EDITOR", again.get("role"));
    }

    @Test
    void memberListExposesOnlyMinimalFields() {
        List<Map<String, Object>> rows = members.list(1L, 1L, "ADMIN");

        assertTrue(rows.size() >= 1);
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList("memberId", "userId", "role", "revision")),
                rows.get(0).keySet());
    }

    // ------------------------------------------------------------------ fixtures

    private void user(long id, String username, String role) {
        jdbc.update("INSERT INTO t_sys_user(id,username,password,real_name,role,status,deleted)"
                + " VALUES(?,?,'x',?,?,1,0)", id, username, username, role);
    }

    private void project(long id, String name, long owner) {
        jdbc.update("INSERT INTO t_migration_project(id,name,src_source_id,dest_source_id,create_by,"
                        + "create_time,update_time,deleted) VALUES(?,?,1,2,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                id, name, owner);
    }

    private void member(long projectId, long userId, String role) {
        String column = jdbc.queryForObject("SELECT COUNT(*) FROM t_project_member"
                + " WHERE project_id=? AND user_id=?", Integer.class, projectId, userId) > 0 ? "UPDATE" : "INSERT";
        if ("UPDATE".equals(column)) {
            jdbc.update("UPDATE t_project_member SET role=?, deleted=0, revision=revision+1"
                    + " WHERE project_id=? AND user_id=?", role, projectId, userId);
        } else {
            jdbc.update("INSERT INTO t_project_member(project_id,user_id,role,revision,create_by,update_by,"
                            + "create_time,update_time,deleted) VALUES(?,?,?,1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                    projectId, userId, role, userId, userId);
        }
    }
}
