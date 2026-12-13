package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class EtlChainSnapshotTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HASH = repeat('a');
    private static final String TARGET = repeat('b');
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";

    @Test
    void frozenChainIsRecompiledAfterIntegerNodeRoundTripAndDefaultInsertion() throws Exception {
        ObjectNode snapshot = snapshot();
        EtlChainPlanner.validateSnapshot(snapshot);
        ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        JsonNode roundTrip = persisted.readTree(snapshot.toString());
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(roundTrip));
        assertEquals(5, roundTrip.at("/plan/steps").size());
        assertEquals("rename", roundTrip.at("/plan/steps/0/nodeId").textValue());
        assertEquals("project", roundTrip.at("/plan/steps/4/nodeId").textValue());
        assertFalse(roundTrip.at("/plan/outputFields/1/nullable").booleanValue());
        assertFalse(roundTrip.at("/definition/nodes/6/config").has("batchSize"));
    }

    @Test
    void definitionArrayOrderDoesNotChangeEdgeOrderedPlan() {
        ObjectNode snapshot = snapshot();
        ArrayNode nodes = (ArrayNode) snapshot.at("/definition/nodes");
        JsonNode first = nodes.remove(0);
        nodes.add(first);
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(snapshot));
        assertEquals("rename", snapshot.at("/plan/steps/0/nodeId").textValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"protocol", "definitionProtocol", "capability", "extraRoot", "extraPlan", "stepOrder",
            "stepId", "stepConfig", "stepInput", "stepOutput", "output", "mapping", "budgets", "sourceId",
            "sourceAsset", "sourceFields", "sourceSize", "sourceHash", "storage", "sinkId", "sinkConnection",
            "sinkTable", "reference", "referenceHash", "target", "definitionPredicate"})
    void changedFrozenBindingOrDerivedSchemaCannotBeBootstrapped(String change) {
        ObjectNode snapshot = snapshot();
        ObjectNode plan = (ObjectNode) snapshot.get("plan");
        ObjectNode source = (ObjectNode) plan.get("source");
        ObjectNode sink = (ObjectNode) plan.get("sink");
        ObjectNode step = (ObjectNode) plan.withArray("steps").get(0);
        ObjectNode ref = (ObjectNode) snapshot.withArray("connections").get(0);
        switch (change) {
            case "protocol": snapshot.put("protocolVersion", 1); break;
            case "definitionProtocol": ((ObjectNode) snapshot.get("definition")).put("protocolVersion", 1); break;
            case "capability": snapshot.put("capabilityVersion", "file-jdbc-v1"); break;
            case "extraRoot": snapshot.put("extra", true); break;
            case "extraPlan": plan.put("extra", true); break;
            case "stepOrder": plan.withArray("steps").add(plan.withArray("steps").remove(0)); break;
            case "stepId": step.put("nodeId", "other"); break;
            case "stepConfig": step.set("config", JSON.createObjectNode().putArray("mappings")); break;
            case "stepInput": ((ObjectNode) step.withArray("inputFields").get(0)).put("nullable", true); break;
            case "stepOutput": ((ObjectNode) step.withArray("outputFields").get(0)).put("name", "other"); break;
            case "output": ((ObjectNode) plan.withArray("outputFields").get(1)).put("scale", 3); break;
            case "mapping": ((ObjectNode) plan.withArray("mappings").get(0)).put("target", "other"); break;
            case "budgets": ((ObjectNode) plan.get("budgets")).put("maxRows", 3); break;
            case "sourceId": source.put("nodeId", "other"); break;
            case "sourceAsset": source.put("assetId", "80000000-0000-8000-8000-000000000002"); break;
            case "sourceFields": ((ObjectNode) source.withArray("fields").get(0)).put("nullable", true); break;
            case "sourceSize": source.put("sizeBytes", 0); break;
            case "sourceHash": source.put("sha256", "bad"); break;
            case "storage": source.put("storageIdentity", "bad"); break;
            case "sinkId": sink.put("nodeId", "other"); break;
            case "sinkConnection": sink.put("connectionId", 3); break;
            case "sinkTable": sink.put("table", "other"); break;
            case "reference": ref.put("credentialRef", "datasource:3"); break;
            case "referenceHash": ref.put("configurationHash", repeat('c')); break;
            case "target": snapshot.withArray("targetKeys").set(0, JSON.getNodeFactory().textNode(repeat('c'))); break;
            case "definitionPredicate": ((ObjectNode) snapshot.at("/definition/nodes/2/config/predicate")).put("value", 2); break;
            default: fail(change);
        }
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
    }

    @Test
    void protocolTwoPersistsAndUnknownCommitRetainsAllStepsAndReservation() {
        StoreFixture fixture = new StoreFixture();
        Map<String, Object> run = fixture.run();
        String id = (String) run.get("id");
        assertEquals(2L, ((Number) run.get("protocolVersion")).longValue());
        assertEquals(7, ((List<?>) run.get("steps")).size());
        fixture.store.transitionRun(id, 1, "QUEUED", "STARTING", NONE);
        fixture.store.transitionRun(id, 2, "STARTING", "RUNNING", NONE);
        assertEquals(2L, ((Number) fixture.store.checkExecutionLease(id, 2,
                (String) run.get("snapshotHash")).get("protocolVersion")).longValue());
        fixture.store.transitionRun(id, 2, "RUNNING", "COMMITTING", NONE);
        fixture.store.transitionRun(id, 2, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        assertTrue(fixture.store.isTargetLocked(TARGET));
        assertEquals(7, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_step_run WHERE run_id=? AND status='COMMIT_OUTCOME_UNKNOWN' AND execution_generation=2", Integer.class, id));
        assertEquals("COMMIT_OUTCOME_UNKNOWN", fixture.store.getRun(id).get("status"));
        EtlFlowException blocked = assertThrows(EtlFlowException.class,
                () -> fixture.store.createRun(7, fixture.flow, fixture.version, "another-run", () -> { }));
        assertEquals("ETL_TARGET_BUSY", blocked.getCode());
        assertTrue(fixture.store.isTargetLocked(TARGET));
        fixture.store.transitionRun(id, 2, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", COMMIT_CONFIRMED);
        assertFalse(fixture.store.hasTargetLocks());
    }

    @ParameterizedTest
    @ValueSource(strings = {"t_etl_flow_version", "t_etl_run"})
    void persistedProtocolMismatchCannotAcquireLeaseOrReleaseReservation(String table) {
        StoreFixture fixture = new StoreFixture();
        Map<String, Object> run = fixture.run();
        String id = (String) run.get("id");
        fixture.store.transitionRun(id, 1, "QUEUED", "STARTING", NONE);
        fixture.store.transitionRun(id, 2, "STARTING", "RUNNING", NONE);
        fixture.jdbc.update("UPDATE " + table + " SET protocol_version=1");
        EtlFlowException failed = assertThrows(EtlFlowException.class,
                () -> fixture.store.checkExecutionLease(id, 2, (String) run.get("snapshotHash")));
        assertEquals("ETL_SNAPSHOT_CORRUPT", failed.getCode());
        assertEquals(503, failed.getStatus());
        assertThrows(EtlFlowException.class,
                () -> fixture.store.transitionRun(id, 2, "RUNNING", "FAILED", PRE_COMMIT_ROLLBACK_CONFIRMED));
        assertTrue(fixture.store.isTargetLocked(TARGET));
        assertEquals("RUNNING", fixture.store.getRun(id).get("status"));
    }

    private static ObjectNode graph() {
        ObjectNode graph = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        ObjectNode file = nodes.addObject().put("id", "file").put("kind", "FILE_SOURCE");
        ObjectNode fileConfig = file.putObject("config").put("assetId", ASSET).put("format", "CSV");
        ArrayNode fields = fileConfig.putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", true).put("precision", 20).put("scale", 4);
        map(nodes, "rename", "id", "key");
        nodes.addObject().put("id", "filter").put("kind", "FILTER").putObject("config")
                .putObject("predicate").put("op", "GE").put("field", "key").put("value", 1);
        nodes.addObject().put("id", "nulls").put("kind", "NULL_POLICY").putObject("config")
                .putArray("fields").addObject().put("name", "amount").put("action", "DEFAULT").put("value", new java.math.BigDecimal("0.0000"));
        nodes.addObject().put("id", "cast").put("kind", "TYPE_CAST").putObject("config")
                .putArray("fields").addObject().put("name", "amount").put("type", "DECIMAL")
                .put("nullable", false).put("precision", 20).put("scale", 4);
        map(nodes, "project", "key", "id");
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "result");
        ArrayNode edges = graph.putArray("edges");
        String[] ids = {"file", "rename", "filter", "nulls", "cast", "project", "sink"};
        for (int i = 0; i < ids.length - 1; i++) {
            edges.addObject().put("id", "e" + i).put("source", ids[i]).put("sourcePort", "out")
                    .put("target", ids[i + 1]).put("targetPort", "in");
        }
        return graph;
    }

    private static void map(ArrayNode nodes, String id, String from, String to) {
        ArrayNode mappings = nodes.addObject().put("id", id).put("kind", "MAP").putObject("config").putArray("mappings");
        mappings.addObject().put("source", from).put("target", to);
        mappings.addObject().put("source", "amount").put("target", "amount");
    }

    private static ObjectNode snapshot() {
        ObjectNode definition = graph();
        ObjectNode derived = EtlChainPlanner.compile(definition);
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", "file-chain-v1");
        snapshot.set("definition", definition);
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode source = plan.putObject("source").put("nodeId", "file").put("assetId", ASSET)
                .put("sizeBytes", 20).put("sha256", HASH).put("storageIdentity", HASH).put("format", "CSV");
        source.set("fields", definition.at("/nodes/0/config/fields").deepCopy());
        plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2).put("configurationHash", HASH)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", "result").put("tableIdentity", TARGET);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        plan.set("budgets", EtlChainContract.validate(definition).at("/nodes/6/config").deepCopy());
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", HASH).put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    private static String repeat(char value) {
        char[] chars = new char[64];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }

    private static final class StoreFixture {
        final JdbcTemplate jdbc;
        final EtlFlowStore store;
        final String flow;
        final String version;

        StoreFixture() {
            JdbcDataSource dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:etl-chain-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
            jdbc = new JdbcTemplate(dataSource);
            store = new EtlFlowStore(jdbc, new DataSourceTransactionManager(dataSource), JSON);
            flow = (String) store.create(7, "flow", "chain", "", graph()).get("id");
            version = (String) store.publish(7, flow, 1, "publish", ignored -> snapshot()).get("id");
        }

        Map<String, Object> run() {
            return store.createRun(7, flow, version, "run", () -> { });
        }
    }
}
