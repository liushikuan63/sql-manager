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

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFlowStore.OutcomeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class EtlFileStringChainTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ASSET = "80000000-0000-8000-8000-000000000001";
    private static final String HASH = EtlJdbcCompiler.hash("synthetic-string-chain-binding");
    private static final String TARGET = EtlJdbcCompiler.hash("synthetic-string-chain-target");

    @ParameterizedTest
    @ValueSource(strings = {"TRIM", "LOWER", "UPPER"})
    void freezesStrictStringStepsAndRetainsIndependentSchemas(String action) {
        ObjectNode definition = graph(action);
        ObjectNode before = definition.deepCopy();
        ObjectNode derived = EtlChainPlanner.compile(definition);
        JsonNode step = derived.at("/steps/0");
        assertEquals("op0", step.path("nodeId").textValue());
        assertEquals("STRING", step.path("kind").textValue());
        assertEquals(action, step.at("/config/fields/0/action").textValue());
        assertEquals(before.at("/nodes/0/config/fields"), step.get("inputFields"));
        assertEquals(step.get("inputFields"), step.get("outputFields"));
        assertEquals(step.get("outputFields"), derived.get("outputFields"));
        assertEquals(before, definition);
        object(definition, "/nodes/1/config/fields/0").put("action", "OTHER");
        object(definition, "/nodes/0/config/fields/0").put("maxLength", 1);
        assertEquals(action, step.at("/config/fields/0/action").textValue());
        assertEquals(50, step.at("/inputFields/0/maxLength").intValue());
        object(derived, "/steps/0/inputFields/0").put("nullable", false);
        assertTrue(step.at("/outputFields/0/nullable").booleanValue());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 16})
    void keepsTheExistingOneToSixteenStepBudget(int count) {
        String[] actions = new String[count];
        Arrays.fill(actions, "TRIM");
        assertEquals(count, EtlChainPlanner.compile(graph(actions)).path("steps").size());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 17})
    void rejectsStepCountsOutsideTheExistingBudget(int count) {
        String[] actions = new String[count];
        Arrays.fill(actions, "TRIM");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlGraphContract.validate(graph(actions)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknownAction", "duplicateField", "missingField", "numericField", "extraConfig", "extraOperation", "emptyFields"})
    void rejectsMalformedOrNonStringOperations(String change) {
        ObjectNode definition = graph("TRIM");
        ObjectNode config = object(definition, "/nodes/1/config");
        ObjectNode operation = object(config, "/fields/0");
        switch (change) {
            case "unknownAction": operation.put("action", "REPLACE"); break;
            case "duplicateField": ((ArrayNode) config.get("fields")).add(operation.deepCopy()); break;
            case "missingField": operation.put("name", "absent"); break;
            case "numericField": operation.put("name", "id"); break;
            case "extraConfig": config.put("locale", "en"); break;
            case "extraOperation": operation.put("value", "x"); break;
            case "emptyFields": config.putArray("fields"); break;
            default: fail(change);
        }
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.compile(definition));
    }

    @Test
    void usesTheSchemaAtEachStepAlongsideExistingOperators() {
        ObjectNode definition = graph("TRIM", "TRIM", "TRIM", "TRIM", "TRIM", "TRIM");
        ObjectNode map = object(definition, "/nodes/2").put("kind", "MAP");
        ArrayNode mappings = map.putObject("config").putArray("mappings");
        mappings.addObject().put("source", "label").put("target", "normalized");
        mappings.addObject().put("source", "id").put("target", "id");
        object(definition, "/nodes/3").put("kind", "FILTER").putObject("config")
                .putObject("predicate").put("op", "NE").put("field", "normalized").put("value", "discard");
        object(definition, "/nodes/4").put("kind", "TYPE_CAST").putObject("config")
                .putArray("fields").addObject().put("name", "id").put("type", "STRING")
                .put("nullable", false).put("maxLength", 20);
        object(definition, "/nodes/5/config/fields/0").put("name", "id").put("action", "UPPER");
        object(definition, "/nodes/6").put("kind", "NULL_POLICY").putObject("config")
                .putArray("fields").addObject().put("name", "normalized").put("action", "DEFAULT").put("value", "unknown");
        ObjectNode derived = EtlChainPlanner.compile(definition);
        assertEquals("STRING", derived.at("/steps/4/inputFields/1/type").textValue());
        assertEquals("normalized", derived.at("/outputFields/0/name").textValue());
        assertFalse(derived.at("/outputFields/0/nullable").booleanValue());
        object(definition, "/nodes/1/config/fields/0").put("name", "id");
        assertEquals("ETL_CHAIN_SCHEMA_INVALID", assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlChainPlanner.compile(definition)).getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"JDBC_SOURCE", "HTTP_SOURCE", "FILE_SINK", "HTTP_FILE_SINK", "PROTOCOL_ONE"})
    void permitsLinearEndpointsAndKeepsProtocolOneClosed(String change) {
        ObjectNode definition = graph("TRIM");
        if ("PROTOCOL_ONE".equals(change)) definition.put("protocolVersion", 1);
        if ("JDBC_SOURCE".equals(change)) {
            object(definition, "/nodes/0").put("kind", "JDBC_SOURCE").putObject("config")
                    .put("dataSourceId", 1).put("schema", "public").put("table", "source_table");
        }
        if ("HTTP_SOURCE".equals(change) || "HTTP_FILE_SINK".equals(change)) {
            ObjectNode source = object(definition, "/nodes/0").put("kind", "HTTP_SOURCE");
            ObjectNode config = (ObjectNode) source.get("config");
            config.remove("assetId");
            config.put("url", "https://export.example/records").put("maxBytes", 1024);
        }
        if (change.endsWith("FILE_SINK")) {
            object(definition, "/nodes/2").put("kind", "FILE_SINK").putObject("config").put("format", "CSV");
        }
        if ("PROTOCOL_ONE".equals(change)) {
            assertEquals("ETL_OPERATOR_UNAVAILABLE", assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlGraphContract.validate(definition)).getCode());
        } else {
            assertDoesNotThrow(() -> EtlGraphContract.validate(definition));
        }
    }

    @Test
    void canonicalSnapshotSurvivesPersistenceButCannotUpgradeAnOldGraph() throws Exception {
        ObjectNode snapshot = snapshot(graph("TRIM", "LOWER", "UPPER"), "file-chain-v2");
        EtlChainPlanner.validateSnapshot(snapshot);
        ObjectMapper persisted = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(persisted.readTree(snapshot.toString())));
        ObjectNode old = snapshot(legacyGraph(), "file-chain-v1");
        assertDoesNotThrow(() -> EtlChainPlanner.validateSnapshot(old));
        old.put("capabilityVersion", "file-chain-v2");
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(old));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file-chain-v1", "jdbc-chain-v1", "http-chain-v1", "file-output-v1", "file-output-v2",
            "http-file-output-v1", "http-file-output-v2", "file-dag-v2", "file-chain-v3", "FILE-CHAIN-V2"})
    void stringSnapshotCannotBeRelabeledAsAnyOtherCapability(String capability) {
        ObjectNode snapshot = snapshot(graph("TRIM"), "file-chain-v2");
        snapshot.put("capabilityVersion", capability);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
        if (EtlFileOutputContract.supports(capability)) {
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(snapshot));
        }
        if (EtlDagPlanner.supports(capability)) {
            assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(snapshot));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stepAction", "definitionAction", "input", "output", "finalSchema", "mapping", "budget", "reference", "target"})
    void snapshotRecompilationRejectsTampering(String change) {
        ObjectNode snapshot = snapshot(graph("TRIM"), "file-chain-v2");
        switch (change) {
            case "stepAction": object(snapshot, "/plan/steps/0/config/fields/0").put("action", "LOWER"); break;
            case "definitionAction": object(snapshot, "/definition/nodes/1/config/fields/0").put("action", "UPPER"); break;
            case "input": object(snapshot, "/plan/steps/0/inputFields/0").put("maxLength", 49); break;
            case "output": object(snapshot, "/plan/steps/0/outputFields/0").put("nullable", false); break;
            case "finalSchema": object(snapshot, "/plan/outputFields/0").put("maxLength", 49); break;
            case "mapping": object(snapshot, "/plan/mappings/0").put("target", "other"); break;
            case "budget": object(snapshot, "/plan/budgets").put("maxRows", 1); break;
            case "reference": object(snapshot, "/connections/0").put("credentialRef", "datasource:3"); break;
            case "target": ((ArrayNode) snapshot.get("targetKeys")).set(0, JSON.getNodeFactory().textNode(HASH)); break;
            default: fail(change);
        }
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlChainPlanner.validateSnapshot(snapshot));
    }

    @Test
    void persistedV2KeepsTheExistingUnknownOutcomeAndTargetExclusionRules() {
        ObjectNode definition = graph("TRIM");
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:etl-string-chain-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource), JSON);
        String flow = (String) store.create(7, "create", "string chain", "", definition).get("id");
        String version = (String) store.publish(7, flow, 1, "publish", ignored -> snapshot(definition, "file-chain-v2")).get("id");
        JsonNode persisted = (JsonNode) store.getVersion(flow, version).get("snapshot");
        assertEquals("file-chain-v2", persisted.path("capabilityVersion").textValue());
        EtlChainPlanner.validateSnapshot(persisted);
        Map<String, Object> run = store.createRun(7, flow, version, "run", () -> { });
        String id = (String) run.get("id");
        assertEquals(3, ((List<?>) run.get("steps")).size());
        store.transitionRun(id, 1, "QUEUED", "STARTING", NONE);
        store.transitionRun(id, 2, "STARTING", "RUNNING", NONE);
        assertEquals("RUNNING", store.checkExecutionLease(id, 2, (String) run.get("snapshotHash")).get("status"));
        store.transitionRun(id, 2, "RUNNING", "COMMITTING", NONE);
        store.transitionRun(id, 2, "COMMITTING", "COMMIT_OUTCOME_UNKNOWN", NONE);
        assertTrue(store.isTargetLocked(TARGET));
        assertEquals("ETL_TARGET_BUSY", assertThrows(EtlFlowException.class,
                () -> store.createRun(7, flow, version, "second", () -> { })).getCode());
        assertTrue(store.isTargetLocked(TARGET));
        store.transitionRun(id, 2, "COMMIT_OUTCOME_UNKNOWN", "SUCCEEDED", COMMIT_CONFIRMED);
        assertFalse(store.hasTargetLocks());
    }

    private static ObjectNode graph(String... actions) {
        ObjectNode definition = JSON.createObjectNode().put("protocolVersion", 2);
        ArrayNode nodes = definition.putArray("nodes");
        ArrayNode fields = nodes.addObject().put("id", "source").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "CSV").putArray("fields");
        fields.addObject().put("name", "label").put("type", "STRING").put("nullable", true).put("maxLength", 50);
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        ArrayNode edges = definition.putArray("edges");
        String previous = "source";
        for (int i = 0; i < actions.length; i++) {
            String id = "op" + i;
            nodes.addObject().put("id", id).put("kind", "STRING").putObject("config")
                    .putArray("fields").addObject().put("name", "label").put("action", actions[i]);
            edge(edges, previous, id);
            previous = id;
        }
        nodes.addObject().put("id", "sink").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "result");
        edge(edges, previous, "sink");
        return definition;
    }

    private static ObjectNode legacyGraph() {
        ObjectNode graph = graph("TRIM");
        ObjectNode step = object(graph, "/nodes/1").put("kind", "MAP");
        step.putObject("config").set("mappings", EtlChainPlanner.identityMappings(graph.at("/nodes/0/config/fields")));
        return graph;
    }

    private static ObjectNode snapshot(ObjectNode definition, String capability) {
        ObjectNode derived = EtlChainPlanner.compile(definition);
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", capability);
        snapshot.set("definition", definition.deepCopy());
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode source = plan.putObject("source").put("nodeId", "source").put("assetId", ASSET)
                .put("sizeBytes", 20).put("sha256", HASH).put("storageIdentity", HASH).put("format", "CSV");
        source.set("fields", definition.at("/nodes/0/config/fields").deepCopy());
        plan.putObject("sink").put("nodeId", "sink").put("connectionId", 2).put("configurationHash", HASH)
                .put("dialect", "POSTGRESQL").put("schema", "public").put("table", "result").put("tableIdentity", TARGET);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        ObjectNode validated = EtlChainContract.validate(definition);
        for (JsonNode node : validated.get("nodes")) {
            if ("JDBC_SINK".equals(node.path("kind").textValue())) plan.set("budgets", node.get("config").deepCopy());
        }
        snapshot.putArray("connections").addObject().put("id", 2).put("configurationHash", HASH).put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(TARGET);
        return snapshot;
    }

    private static void edge(ArrayNode edges, String source, String target) {
        edges.addObject().put("id", source + "_" + target).put("source", source).put("sourcePort", "out")
                .put("target", target).put("targetPort", "in");
    }

    private static ObjectNode object(JsonNode root, String pointer) {
        return (ObjectNode) root.at(pointer);
    }
}
