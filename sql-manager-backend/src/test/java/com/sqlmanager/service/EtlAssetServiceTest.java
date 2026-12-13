package com.sqlmanager.service;

import com.sqlmanager.common.security.EtlAssetException;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Asset lifecycle, sharing, consumer refs and the 100/101 fanout boundary. */
class EtlAssetServiceTest {

    private JdbcTemplate jdbc;
    private EtlAssetService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:asset-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql"),
                new ClassPathResource("sql/migration/v9-h2.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO t_operation_event_head (id,last_sequence,last_hash,revision,updated_at)"
                + " VALUES (1,0,?,0,CURRENT_TIMESTAMP)", OperationEventService.ZERO_HASH);
        jdbc.update("INSERT INTO t_migration_project (id,name,src_source_id,dest_source_id,create_by)"
                + " VALUES (5,'p5',1,2,1)");
        jdbc.update("INSERT INTO t_migration_project (id,name,src_source_id,dest_source_id,create_by)"
                + " VALUES (6,'p6',1,2,1)");
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        service = new EtlAssetService(jdbc, new ProjectAccessService(jdbc),
                new OperationEventService(jdbc, manager), manager);
        flow("aaaaaaaa-0000-0000-0000-000000000001", 5L);
    }

    @Test
    void createSaveAndPublishKeepImmutableVersions() {
        Map<String, Object> created = service.createAsset("PROJECT", 5L, "customer",
                "TABLE", "{\"v\":1}", 1L, "ADMIN", key("CREATE00000000001"));
        String id = (String) created.get("assetId");
        assertEquals("DRAFT", created.get("lifecycleState"));
        assertEquals(1L, ((Number) created.get("currentVersionNo")).longValue());

        Map<String, Object> saved = service.saveDraft(id, "{\"v\":2}", 1L, 1L, "ADMIN",
                key("SAVE0000000000001"));
        assertEquals(2L, ((Number) saved.get("currentVersionNo")).longValue());
        assertEquals(2L, ((Number) saved.get("revision")).longValue());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_version WHERE asset_id=?",
                Integer.class, id).intValue());

        Map<String, Object> published = service.publishAsset(id, 2L, 1L, "ADMIN",
                key("PUBLISH0000000001"));
        assertEquals("PUBLISHED", published.get("lifecycleState"));
        assertEquals("{\"v\":2}", jdbc.queryForObject("SELECT definition_json FROM t_etl_asset_version"
                + " WHERE asset_id=? AND version_no=2", String.class, id));
        assertEquals("{\"v\":1}", jdbc.queryForObject("SELECT definition_json FROM t_etl_asset_version"
                + " WHERE asset_id=? AND version_no=1", String.class, id));
    }

    @Test
    void shareGrantLetsTargetProjectReferenceAndRevokeBlocksNewRefs() {
        String asset = (String) service.createAsset("PROJECT", 5L, "shared", "TABLE", "{}", 1L,
                "ADMIN", key("SHARE000000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("SHARE000000000002"));
        String foreignFlow = "bbbbbbbb-0000-0000-0000-000000000002";
        flow(foreignFlow, 6L);

        assertThrows(EtlAssetException.class, () -> service.setFlowRefs(foreignFlow, 1L,
                Collections.singletonList(new EtlAssetService.RefSpec("out", asset, "LATEST", null)),
                null, 1L, "ADMIN", key("SHARE000000000003")));

        service.grantShare(asset, 6L, 1L, "ADMIN", key("SHARE000000000004"));
        Map<String, Object> refs = service.setFlowRefs(foreignFlow, 1L,
                Collections.singletonList(new EtlAssetService.RefSpec("out", asset, "LATEST", null)),
                null, 1L, "ADMIN", key("SHARE000000000005"));
        assertEquals(1, ((Number) refs.get("refCount")).intValue());

        service.revokeShare(asset, 6L, 1L, "ADMIN", key("SHARE000000000006"));
        assertThrows(EtlAssetException.class, () -> service.setFlowRefs(foreignFlow, 2L,
                Collections.singletonList(new EtlAssetService.RefSpec("out", asset, "LATEST", null)),
                null, 1L, "ADMIN", key("SHARE000000000007")));
    }

    @Test
    void archiveRejectsActiveConsumerAndSucceedsAfterRefsRemoved() {
        String asset = (String) service.createAsset("PROJECT", 5L, "in-use", "TABLE", "{}", 1L,
                "ADMIN", key("ARCHIVE0000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("ARCHIVE0000000002"));
        String flowId = "aaaaaaaa-0000-0000-0000-000000000001";
        service.setFlowRefs(flowId, 1L, Collections.singletonList(
                new EtlAssetService.RefSpec("out", asset, "LATEST", null)), null, 1L, "ADMIN",
                key("ARCHIVE0000000003"));
        assertThrows(EtlAssetException.class,
                () -> service.archiveAsset(asset, 2L, 1L, "ADMIN", key("ARCHIVE0000000004")));

        service.setFlowRefs(flowId, 1L, Collections.emptyList(), 1L, 1L, "ADMIN", key("ARCHIVE0000000005"));
        Map<String, Object> archived = service.archiveAsset(asset, 2L, 1L, "ADMIN", key("ARCHIVE0000000006"));
        assertEquals("ARCHIVED", archived.get("lifecycleState"));
    }

    @Test
    void latestFanoutUpdatesAllActiveOwnersAtOneHundred() {
        String asset = (String) service.createAsset("PROJECT", 5L, "fan", "TABLE", "{}", 1L,
                "ADMIN", key("FAN10000000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("FAN10000000000002"));
        String flowId = "aaaaaaaa-0000-0000-0000-000000000001";
        for (int version = 1; version <= 100; version++) {
            service.setFlowRefs(flowId, version, Collections.singletonList(
                    new EtlAssetService.RefSpec("out", asset, "LATEST", null)), null, 1L, "ADMIN",
                    key(String.format("FAN100%011d", version)));
        }
        service.saveDraft(asset, "{\"v\":2}", 2L, 1L, "ADMIN", key("FAN10000000000003"));
        Map<String, Object> published = service.publishAsset(asset, 3L, 1L, "ADMIN", key("FAN10000000000004"));
        assertEquals("PUBLISHED", published.get("lifecycleState"));
        assertEquals(100, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_consumer_head ch"
                + " JOIN t_etl_asset_ref r ON r.consumer_revision_id=ch.revision_id"
                + " WHERE r.asset_id=? AND r.resolved_asset_version_no=2", Integer.class, asset).intValue());
        assertEquals(100, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_ref r"
                + " WHERE r.asset_id=? AND r.resolved_asset_version_no=1", Integer.class, asset).intValue());
    }

    @Test
    void fanoutRejectsOneHundredAndOneWithZeroWrites() {
        String asset = (String) service.createAsset("PROJECT", 5L, "fan-over", "TABLE", "{}", 1L,
                "ADMIN", key("FAN10100000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("FAN10100000000002"));
        String flowId = "aaaaaaaa-0000-0000-0000-000000000001";
        for (int version = 1; version <= 101; version++) {
            service.setFlowRefs(flowId, version, Collections.singletonList(
                    new EtlAssetService.RefSpec("out", asset, "LATEST", null)), null, 1L, "ADMIN",
                    key(String.format("FAN101%011d", version)));
        }
        service.saveDraft(asset, "{\"v\":2}", 2L, 1L, "ADMIN", key("FAN10100000000003"));
        Long headsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_consumer_head", Long.class);
        assertThrows(EtlAssetException.class,
                () -> service.publishAsset(asset, 3L, 1L, "ADMIN", key("FAN10100000000004")));
        assertEquals("DRAFT", jdbc.queryForObject("SELECT lifecycle_state FROM t_etl_asset WHERE id=?",
                String.class, asset));
        assertEquals(headsBefore.longValue(),
                jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_consumer_head", Long.class).longValue());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_consumer_head ch"
                + " JOIN t_etl_asset_ref r ON r.consumer_revision_id=ch.revision_id"
                + " WHERE r.asset_id=? AND r.resolved_asset_version_no=2", Integer.class, asset).intValue());
    }

    @Test
    void immutablePinDoesNotDriftOnPublish() {
        String asset = (String) service.createAsset("PROJECT", 5L, "pinned", "TABLE", "{}", 1L,
                "ADMIN", key("PIN00000000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("PIN00000000000002"));
        String flowId = "aaaaaaaa-0000-0000-0000-000000000001";
        service.setFlowRefs(flowId, 1L, Collections.singletonList(
                new EtlAssetService.RefSpec("out", asset, "IMMUTABLE", 1L)), null, 1L, "ADMIN",
                key("PIN00000000000003"));
        service.saveDraft(asset, "{\"v\":2}", 2L, 1L, "ADMIN", key("PIN00000000000004"));
        service.publishAsset(asset, 3L, 1L, "ADMIN", key("PIN00000000000005"));
        assertEquals(1L, jdbc.queryForObject("SELECT r.resolved_asset_version_no FROM t_etl_asset_ref r"
                + " JOIN t_etl_consumer_head ch ON ch.revision_id=r.consumer_revision_id"
                + " WHERE ch.flow_id=? AND r.asset_id=?", Long.class, flowId, asset).longValue());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_consumer_head WHERE flow_id=?",
                Long.class, flowId).longValue());
    }

    @Test
    void idempotentReplayReturnsSameAsset() {
        String first = (String) service.createAsset("PROJECT", 5L, "idem", "TABLE", "{}", 1L, "ADMIN",
                key("IDEMASSET00000001")).get("assetId");
        Map<String, Object> replay = service.createAsset("PROJECT", 5L, "idem", "TABLE", "{}", 1L,
                "ADMIN", key("IDEMASSET00000001"));
        assertEquals(first, replay.get("assetId"));
        assertEquals(true, replay.get("replayed"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset WHERE scope_id=5",
                Integer.class).intValue());
    }

    @Test
    void flowArchivePinsLatestRefsAndUnarchiveDoesNotRestoreLatest() {
        String asset = (String) service.createAsset("PROJECT", 5L, "flow-pin", "TABLE", "{}", 1L,
                "ADMIN", key("FLOWPIN0000000001")).get("assetId");
        service.publishAsset(asset, 1L, 1L, "ADMIN", key("FLOWPIN0000000002"));
        String flowId = "aaaaaaaa-0000-0000-0000-000000000001";
        service.setFlowRefs(flowId, 1L, Collections.singletonList(
                new EtlAssetService.RefSpec("out", asset, "LATEST", null)), null, 1L, "ADMIN",
                key("FLOWPIN0000000003"));

        Map<String, Object> archived = service.archiveFlow(flowId, null, 1L, "ADMIN", key("FLOWPIN0000000004"));
        assertEquals("ARCHIVED", archived.get("lifecycleState"));
        assertEquals("IMMUTABLE", jdbc.queryForObject("SELECT r.mode FROM t_etl_asset_ref r"
                + " JOIN t_etl_consumer_head ch ON ch.revision_id=r.consumer_revision_id"
                + " WHERE ch.flow_id=? AND r.asset_id=?", String.class, flowId, asset));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_ref WHERE asset_id=?",
                Integer.class, asset).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_ref WHERE asset_id=?"
                + " AND mode='LATEST'", Integer.class, asset).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_ref WHERE asset_id=?"
                + " AND mode='IMMUTABLE'", Integer.class, asset).intValue());

        Map<String, Object> active = service.unarchiveFlow(flowId, 1L, 1L, "ADMIN", key("FLOWPIN0000000005"));
        assertEquals("ACTIVE", active.get("lifecycleState"));
        assertEquals("IMMUTABLE", jdbc.queryForObject("SELECT r.mode FROM t_etl_asset_ref r"
                + " JOIN t_etl_consumer_head ch ON ch.revision_id=r.consumer_revision_id"
                + " WHERE ch.flow_id=? AND r.asset_id=?", String.class, flowId, asset));
    }

    @Test
    void flowProjectBindAndTransferUseRevisionCas() {
        String flowId = "cccccccc-0000-0000-0000-000000000003";
        flowOnly(flowId);
        Map<String, Object> bound = service.bindFlowProject(flowId, 6L, null, 1L, "ADMIN",
                key("FLOWBIND000000001"));
        assertEquals(6L, ((Number) bound.get("projectId")).longValue());
        assertEquals(1L, ((Number) bound.get("revision")).longValue());
        Map<String, Object> transferred = service.bindFlowProject(flowId, 5L, 1L, 1L, "ADMIN",
                key("FLOWBIND000000002"));
        assertEquals(5L, ((Number) transferred.get("projectId")).longValue());
        assertEquals(2L, ((Number) transferred.get("revision")).longValue());
        assertThrows(EtlAssetException.class,
                () -> service.bindFlowProject(flowId, 6L, 1L, 1L, "ADMIN", key("FLOWBIND000000003")));
    }

    private void flow(String flowId, long projectId) {
        flowOnly(flowId);
        jdbc.update("INSERT INTO t_etl_flow_project (flow_id,project_id,revision,created_by,created_at)"
                + " VALUES (?,?,1,1,CURRENT_TIMESTAMP)", flowId, projectId);
    }

    private void flowOnly(String flowId) {
        jdbc.update("INSERT INTO t_etl_flow (id,name,description,revision,definition_json,definition_hash,"
                        + "create_by,update_by,create_time,update_time) VALUES (?,'f','d',1,'{}',?,1,1,"
                        + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", flowId, EtlAssetService.sha256("{}"));
    }

    private static String key(String value) {
        StringBuilder padded = new StringBuilder(value);
        while (padded.length() < 16) padded.append('x');
        return padded.toString();
    }
}
