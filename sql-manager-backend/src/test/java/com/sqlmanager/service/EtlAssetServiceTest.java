package com.sqlmanager.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.exception.GlobalExceptionHandler;
import com.sqlmanager.common.security.EtlAssetException;
import com.sqlmanager.controller.EtlAssetController;
import com.sqlmanager.service.audit.OperationEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Asset lifecycle, sharing, consumer refs and the 100/101 fanout boundary. */
class EtlAssetServiceTest {

    private static final String FLOW = "aaaaaaaa-0000-0000-0000-000000000001";
    private static final String REFS = "/etl/assets/flows/{flowId}/versions/{version}/refs";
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
        flow(FLOW, 5L);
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
    void flowScopeResolvesDraftProjectOrGlobalCatalogWithoutMixingScopes() throws Exception {
        MockMvc api = refsApi();
        member(5L, 7L, "EDITOR");
        String local = publishedAsset(5L, "local");
        publishedAsset(6L, "other");
        String global = (String) service.createAsset("GLOBAL", null, "global", "TABLE", "{}", 1L,
                "ADMIN", key("GLOBAL")).get("assetId");
        service.publishAsset(global, 1L, 1L, "ADMIN", key("GLOBAL_PUBLISH"));

        String route = "/etl/assets/flows/{flowId}/scope";
        // Existing drafts do not yet have a version or a reference head.
        api.perform(get(route, FLOW).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.flowId").value(FLOW))
                .andExpect(jsonPath("$.data.scopeType").value("PROJECT"))
                .andExpect(jsonPath("$.data.scopeId").value(5));
        api.perform(get("/etl/assets/catalog").param("scopeType", "PROJECT").param("scopeId", "5")
                        .requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].assetId").value(local));
        api.perform(get(route, FLOW).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.data.scopeType").value("PROJECT"))
                .andExpect(jsonPath("$.data.scopeId").value(5));
        String unbound = "cccccccc-0000-0000-0000-000000000003";
        api.perform(get(route, unbound).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.code").value(404)).andExpect(jsonPath("$.data").doesNotExist());
        flowOnly(unbound);
        api.perform(get(route, unbound).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.data.flowId").value(unbound))
                .andExpect(jsonPath("$.data.scopeType").value("GLOBAL"))
                .andExpect(jsonPath("$.data.scopeId").value(0));
        api.perform(get("/etl/assets/catalog").param("scopeType", "GLOBAL")
                        .requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].assetId").value(global));
        api.perform(get(route, unbound).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.code").value(403)).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void flowScopeRejectsForeignProjectAndRechecksOwnershipAfterTransfer() throws Exception {
        MockMvc api = refsApi();
        member(5L, 7L, "VIEWER");
        member(6L, 8L, "EDITOR");
        String route = "/etl/assets/flows/{flowId}/scope";
        api.perform(get(route, FLOW).requestAttr("userId", 7L).requestAttr("role", "VIEWER"))
                .andExpect(jsonPath("$.data.scopeId").value(5));
        api.perform(get(route, FLOW).param("scopeId", "6").requestAttr("userId", 8L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.code").value(404)).andExpect(jsonPath("$.data").doesNotExist());
        service.bindFlowProject(FLOW, 6L, 1L, 1L, "ADMIN", key("TRANSFER"));
        api.perform(get(route, FLOW).requestAttr("userId", 7L).requestAttr("role", "VIEWER"))
                .andExpect(jsonPath("$.code").value(404)).andExpect(jsonPath("$.data").doesNotExist());
        api.perform(get(route, FLOW).requestAttr("userId", 8L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.scopeType").value("PROJECT"))
                .andExpect(jsonPath("$.data.scopeId").value(6));
    }

    @Test
    void flowRefsReadReturnsCompleteCurrentRevisionAndStalePutCannotClearIt() throws Exception {
        MockMvc api = refsApi();
        member(5L, 7L, "EDITOR");
        String asset = publishedAsset(5L, "local");
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.flowId").value(FLOW))
                .andExpect(jsonPath("$.data.flowVersionNo").value(1))
                .andExpect(jsonPath("$.data.headRevision").value(0))
                .andExpect(jsonPath("$.data.refs", hasSize(0)));

        String initial = "{\"expectedHeadRevision\":0,\"refs\":["
                + "{\"refSlot\":\"z\",\"mode\":\"LATEST\",\"assetId\":\"" + asset + "\"},"
                + "{\"refSlot\":\"a\",\"mode\":\"IMMUTABLE\",\"versionNo\":1,\"assetId\":\"" + asset + "\"}]}";
        api.perform(put(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA")
                        .header("Idempotency-Key", key("INITIAL")).contentType("application/json").content(initial))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.revision").value(1));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(1))
                .andExpect(jsonPath("$.data.refs", hasSize(2)))
                .andExpect(jsonPath("$.data.refs[0].refSlot").value("a"))
                .andExpect(jsonPath("$.data.refs[0].assetId").value(asset))
                .andExpect(jsonPath("$.data.refs[0].mode").value("IMMUTABLE"))
                .andExpect(jsonPath("$.data.refs[0].versionNo").value(1))
                .andExpect(jsonPath("$.data.refs[1].refSlot").value("z"))
                .andExpect(jsonPath("$.data.refs[1].assetId").value(asset))
                .andExpect(jsonPath("$.data.refs[1].mode").value("LATEST"))
                .andExpect(jsonPath("$.data.refs[1].versionNo").doesNotExist());
        api.perform(get(REFS, FLOW, 2).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(0))
                .andExpect(jsonPath("$.data.refs", hasSize(0)));

        api.perform(put(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA")
                        .header("Idempotency-Key", key("STALE")).contentType("application/json")
                        .content("{\"expectedHeadRevision\":0,\"refs\":[]}"))
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.messageKey").value("ETL_ASSET_REVISION_CONFLICT"));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(1))
                .andExpect(jsonPath("$.data.refs", hasSize(2)));
        service.setFlowRefs(FLOW, 1, Collections.emptyList(), 1L, 7L, "DBA", key("CLEAR"));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(2))
                .andExpect(jsonPath("$.data.refs", hasSize(0)));
    }

    @Test
    void flowRefsReadCanRoundTripAndMergeWithoutReplacingOthersOrAcceptingStaleWrites() throws Exception {
        MockMvc api = refsApi();
        member(5L, 7L, "EDITOR");
        String pinned = publishedAsset(5L, "pinned");
        String added = publishedAsset(5L, "added");
        service.setFlowRefs(FLOW, 1, Collections.singletonList(new EtlAssetService.RefSpec(
                "original", pinned, "IMMUTABLE", 1L)), 0L, 7L, "DBA", key("ORIGINAL"));
        service.saveDraft(pinned, "{\"v\":2}", 2L, 1L, "ADMIN", key("CHANGED"));
        service.publishAsset(pinned, 3L, 1L, "ADMIN", key("REPUBLISHED"));

        ObjectMapper mapper = new ObjectMapper();
        JsonNode snapshot = mapper.readTree(api.perform(get(REFS, FLOW, 1)
                        .requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(1))
                .andExpect(jsonPath("$.data.refs[0].versionNo").value(1))
                .andReturn().getResponse().getContentAsByteArray()).get("data");
        ObjectNode request = mapper.createObjectNode();
        request.set("expectedHeadRevision", snapshot.get("headRevision"));
        ArrayNode refs = (ArrayNode) snapshot.get("refs");
        refs.addObject().put("refSlot", "second").put("assetId", added).put("mode", "LATEST");
        request.set("refs", refs);
        api.perform(put(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA")
                        .header("Idempotency-Key", key("MERGE")).contentType("application/json")
                        .content(mapper.writeValueAsBytes(request)))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.revision").value(2));
        api.perform(put(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA")
                        .header("Idempotency-Key", key("OLD")).contentType("application/json")
                        .content("{\"expectedHeadRevision\":1,\"refs\":[]}"))
                .andExpect(jsonPath("$.code").value(409));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.data.headRevision").value(2))
                .andExpect(jsonPath("$.data.refs", hasSize(2)))
                .andExpect(jsonPath("$.data.refs[0].assetId").value(pinned))
                .andExpect(jsonPath("$.data.refs[0].mode").value("IMMUTABLE"))
                .andExpect(jsonPath("$.data.refs[0].versionNo").value(1))
                .andExpect(jsonPath("$.data.refs[1].assetId").value(added));
    }

    @Test
    void flowRefsReadRequiresFlowMembershipAndRejectsEntireSnapshotAfterShareRevocation() throws Exception {
        MockMvc api = refsApi();
        member(5L, 7L, "VIEWER");
        member(6L, 8L, "OWNER");
        String local = publishedAsset(5L, "local");
        String shared = publishedAsset(6L, "shared");
        service.grantShare(shared, 5L, 1L, "ADMIN", key("GRANT"));
        service.setFlowRefs(FLOW, 1, Arrays.asList(new EtlAssetService.RefSpec("a", local, "LATEST", null),
                new EtlAssetService.RefSpec("b", shared, "IMMUTABLE", 1L)), 0L, 1L, "ADMIN", key("MIXED"));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 8L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.code").value(404)).andExpect(jsonPath("$.data").doesNotExist());
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "VIEWER"))
                .andExpect(jsonPath("$.data.refs", hasSize(2)))
                .andExpect(jsonPath("$.data.refs[0].assetId").value(local))
                .andExpect(jsonPath("$.data.refs[1].assetId").value(shared));
        api.perform(put(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "VIEWER")
                        .header("Idempotency-Key", key("NO_WRITE")).contentType("application/json")
                        .content("{\"expectedHeadRevision\":1,\"refs\":[]}"))
                .andExpect(jsonPath("$.code").value(403));
        service.revokeShare(shared, 5L, 1L, "ADMIN", key("REVOKE"));
        api.perform(get(REFS, FLOW, 1).requestAttr("userId", 7L).requestAttr("role", "VIEWER"))
                .andExpect(jsonPath("$.code").value(403)).andExpect(jsonPath("$.data").doesNotExist());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_asset_ref", Integer.class).intValue());
    }

    @Test
    void flowRefsReadDeniesUnboundGlobalFlowToNonAdminAndRejectsInvalidTargets() throws Exception {
        MockMvc api = refsApi();
        String unbound = "cccccccc-0000-0000-0000-000000000003";
        api.perform(get(REFS, unbound, 1).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.code").value(404));
        api.perform(get(REFS, FLOW, 0).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.code").value(400));
        flowOnly(unbound);
        String global = (String) service.createAsset("GLOBAL", null, "global", "TABLE", "{}", 1L,
                "ADMIN", key("GLOBAL")).get("assetId");
        service.publishAsset(global, 1L, 1L, "ADMIN", key("GLOBAL_PUBLISH"));
        service.setFlowRefs(unbound, 1, Collections.singletonList(new EtlAssetService.RefSpec(
                "global", global, "LATEST", null)), 0L, 1L, "ADMIN", key("GLOBAL_REF"));
        api.perform(get(REFS, unbound, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.code").value(403)).andExpect(jsonPath("$.data").doesNotExist());
        api.perform(get(REFS, unbound, 1).requestAttr("userId", 1L).requestAttr("role", "ADMIN"))
                .andExpect(jsonPath("$.data.headRevision").value(1))
                .andExpect(jsonPath("$.data.refs[0].assetId").value(global));
        // Ownership transfer does not implicitly share the old GLOBAL asset with the project.
        member(5L, 7L, "EDITOR");
        service.bindFlowProject(unbound, 5L, null, 1L, "ADMIN", key("TRANSFER"));
        api.perform(get(REFS, unbound, 1).requestAttr("userId", 7L).requestAttr("role", "DBA"))
                .andExpect(jsonPath("$.code").value(403)).andExpect(jsonPath("$.data").doesNotExist());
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

    private MockMvc refsApi() {
        return MockMvcBuilders.standaloneSetup(new EtlAssetController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private String publishedAsset(long projectId, String name) {
        String id = (String) service.createAsset("PROJECT", projectId, name, "TABLE", "{}", 1L,
                "ADMIN", key("CREATE_" + name)).get("assetId");
        service.publishAsset(id, 1L, 1L, "ADMIN", key("PUBLISH_" + name));
        return id;
    }

    private void member(long projectId, long userId, String role) {
        jdbc.update("INSERT INTO t_project_member (project_id,user_id,role,revision,create_by,update_by,"
                + "create_time,update_time) VALUES (?,?,?,1,1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                projectId, userId, role);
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
