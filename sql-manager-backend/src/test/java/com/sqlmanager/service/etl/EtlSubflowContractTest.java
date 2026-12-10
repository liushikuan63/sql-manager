package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Contract section 9.1: strict SUBFLOW config, deterministic inlining, cycles, depth and staleness. */
class EtlSubflowContractTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String INNER_FLOW = "0b6b6e2f-5b8c-4a45-9d5b-4f5c9d5f7c11";
    private static final String OTHER_FLOW = "1c7c7f30-6c9d-4b56-ae6c-5f6d9e6f8d22";
    private static final String THIRD_FLOW = "2d8d8041-7dae-4c67-bf7d-6a7eaf709e33";
    private static final String FOURTH_FLOW = "3e9e9152-8ebf-4d78-c08e-7b8fba81af44";
    private static final String HASH_A = repeat('a', 64);
    private static final String HASH_B = repeat('b', 64);

    // ---------- section 2.2 config ----------

    @Test void acceptsTheExactDeclaredShape() {
        assertDoesNotThrow(() -> EtlSubflowContract.validateConfig(config()));
        ObjectNode many = config();
        ArrayNode input = many.withArray("inputMap");
        ArrayNode output = many.withArray("outputMap");
        // Two rows already exist; fill up to the frozen maximum of 256.
        for (int index = 3; index <= 256; index++) {
            input.addObject().put("outer", "o" + index).put("inner", "i" + index);
            output.addObject().put("inner", "i" + index).put("outer", "p" + index);
        }
        assertEquals(256, input.size());
        assertDoesNotThrow(() -> EtlSubflowContract.validateConfig(many));
        input.addObject().put("outer", "overflow").put("inner", "overflow");
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlSubflowContract.validateConfig(many));
    }

    @Test void rejectsUnknownMissingAndMalformedKeys() {
        List<ObjectNode> invalid = new ArrayList<ObjectNode>();
        invalid.add(with(config(), c -> c.put("extra", true)));
        invalid.add(with(config(), c -> c.remove("flowId")));
        invalid.add(with(config(), c -> c.remove("versionNo")));
        invalid.add(with(config(), c -> c.remove("inputMap")));
        invalid.add(with(config(), c -> c.remove("outputMap")));
        invalid.add(with(config(), c -> c.put("flowId", "")));
        invalid.add(with(config(), c -> c.put("flowId", "-bad")));
        invalid.add(with(config(), c -> c.put("flowId", "_bad")));
        invalid.add(with(config(), c -> c.put("flowId", "a.b")));
        invalid.add(with(config(), c -> c.put("flowId", repeat('a', 37))));
        invalid.add(with(config(), c -> c.put("flowId", 7)));
        invalid.add(with(config(), c -> c.put("versionNo", 0)));
        invalid.add(with(config(), c -> c.put("versionNo", -1)));
        invalid.add(with(config(), c -> c.put("versionNo", 1.5)));
        invalid.add(with(config(), c -> c.put("versionNo", "3")));
        invalid.add(with(config(), c -> c.putArray("inputMap")));
        invalid.add(with(config(), c -> c.putArray("outputMap")));
        invalid.add(with(config(), c -> c.put("inputMap", "x")));
        invalid.add(with(config(), c -> c.put("outputMap", "x")));
        for (ObjectNode candidate : invalid) {
            assertCode("ETL_SUBFLOW_INVALID", () -> EtlSubflowContract.validateConfig(candidate));
        }
    }

    @Test void rejectsDuplicateNonIdentifierAndExtraRowKeys() {
        List<ObjectNode> invalid = new ArrayList<ObjectNode>();
        // Duplicate outer on the input side.
        invalid.add(with(config(), c -> c.withArray("inputMap").addObject().put("outer", "id").put("inner", "other")));
        // Duplicate inner on the input side.
        invalid.add(with(config(), c -> c.withArray("inputMap").addObject().put("outer", "other").put("inner", "uid")));
        // Duplicate inner on the output side.
        invalid.add(with(config(), c -> c.withArray("outputMap").addObject().put("inner", "uid").put("outer", "other")));
        // Duplicate outer on the output side.
        invalid.add(with(config(), c -> c.withArray("outputMap").addObject().put("inner", "other").put("outer", "id")));
        // A third key on a row is outside the strict whitelist.
        invalid.add(with(config(), c -> ((ObjectNode) c.at("/inputMap/0")).put("extra", true)));
        invalid.add(with(config(), c -> ((ObjectNode) c.at("/outputMap/0")).remove("outer")));
        // Blank names are not identifiers; the shared rule trims, so these are the exact parity cases.
        invalid.add(with(config(), c -> ((ObjectNode) c.at("/inputMap/0")).put("outer", "")));
        invalid.add(with(config(), c -> ((ObjectNode) c.at("/inputMap/0")).put("inner", "   ")));
        invalid.add(with(config(), c -> ((ObjectNode) c.at("/outputMap/0")).put("outer", "")));
        for (ObjectNode candidate : invalid) {
            assertCode("ETL_SUBFLOW_INVALID", () -> EtlSubflowContract.validateConfig(candidate));
        }
    }

    // ---------- sections 2.3 and 4.1 resolution ----------

    @Test void rejectsUnknownFlowAndUnknownVersion() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        ObjectNode unknownFlow = outerGraph();
        ((ObjectNode) unknownFlow.at("/nodes/2/config")).put("flowId", OTHER_FLOW);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(unknownFlow, resolver));
        ObjectNode unknownVersion = outerGraph();
        ((ObjectNode) unknownVersion.at("/nodes/2/config")).put("versionNo", 9);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(unknownVersion, resolver));
    }

    @Test void rejectsIneligibleReferencedFlows() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        // Non-empty parameters are a cross-flow concern this contract does not resolve.
        ObjectNode parameterised = innerChain();
        parameterised.putArray("parameters").addObject().put("name", "p1").put("type", "STRING");
        flows.put(INNER_FLOW, parameterised);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(outerGraph(), resolver(flows, HASH_A)));
        // A referenced flow needs exactly one FILE_SOURCE and one JDBC_SINK.
        ObjectNode twoSources = innerChain();
        ((ArrayNode) twoSources.get("nodes")).addObject().put("id", "extra_src").put("kind", "FILE_SOURCE")
                .putObject("config").put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "CSV")
                .set("fields", innerFields());
        flows.put(INNER_FLOW, twoSources);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(outerGraph(), resolver(flows, HASH_A)));
        // LOOKUP never crosses a subflow boundary because state sources do not.
        ObjectNode withLookup = innerChain();
        ObjectNode lookup = ((ArrayNode) withLookup.get("nodes")).addObject().put("id", "lk").put("kind", "LOOKUP");
        ObjectNode lookupConfig = lookup.putObject("config");
        lookupConfig.putArray("match").addObject().put("main", "uid").put("lookup", "uid");
        lookupConfig.putArray("project").addObject().put("lookup", "user_name").put("as", "user_name");
        lookupConfig.put("onMissing", "FAIL");
        flows.put(INNER_FLOW, withLookup);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(outerGraph(), resolver(flows, HASH_A)));
        // JOIN is rejected for the same reason.
        ObjectNode withJoin = innerChain();
        ObjectNode join = ((ArrayNode) withJoin.get("nodes")).addObject().put("id", "jn").put("kind", "JOIN");
        ObjectNode joinConfig = join.putObject("config").put("type", "INNER");
        joinConfig.putArray("keys").addObject().put("left", "uid").put("right", "uid");
        flows.put(INNER_FLOW, withJoin);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(outerGraph(), resolver(flows, HASH_A)));
    }

    @Test void rejectsIncompleteOrMisorderedMaps() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        // The inner source fields are (uid, user_name); dropping one is not a partial projection.
        ObjectNode missing = outerGraph();
        ((ArrayNode) missing.at("/nodes/2/config/inputMap")).remove(1);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(missing, resolver));
        // The same set in a different order is also rejected: coverage is positional.
        ObjectNode reordered = outerGraph();
        ArrayNode rows = (ArrayNode) reordered.at("/nodes/2/config/inputMap");
        ObjectNode first = (ObjectNode) rows.get(0).deepCopy();
        rows.set(0, (ObjectNode) rows.get(1).deepCopy());
        rows.set(1, first);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(reordered, resolver));
        // An outer field that does not exist upstream is a boundary schema problem.
        ObjectNode unknownOuter = outerGraph();
        ((ObjectNode) unknownOuter.at("/nodes/2/config/inputMap/0")).put("outer", "missing_column");
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(unknownOuter, resolver));
        // A matching name with a different declared type is also rejected.
        ObjectNode wrongType = outerGraph();
        ObjectNode field = (ObjectNode) wrongType.at("/nodes/0/config/fields/0");
        field.remove("nullable");
        field.put("type", "STRING").put("maxLength", 20).put("nullable", false);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(wrongType, resolver));
        // The output side must cover the inner sink schema in order as well.
        ObjectNode missingOutput = outerGraph();
        ((ArrayNode) missingOutput.at("/nodes/2/config/outputMap")).remove(1);
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(missingOutput, resolver));
    }

    @Test void inlinesOneLevelIntoPlainStepsWithoutAnySubflowNode() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        ObjectNode compiled = EtlDagPlanner.compile(outerGraph(), resolver);
        List<String> ids = new ArrayList<String>();
        for (JsonNode step : compiled.get("steps")) {
            ids.add(step.get("nodeId").textValue());
            assertNotEquals("SUBFLOW", step.get("kind").textValue());
        }
        // project -> sub__in -> sub__normalize -> sub__recheck -> sub__out
        assertEquals(Arrays.asList("project", "sub__in", "sub__normalize", "sub__recheck", "sub__out"), ids);
        assertEquals("MAP", compiled.at("/steps/1/kind").asText());
        assertEquals("uid", compiled.at("/steps/1/config/mappings/0/target").asText());
        assertEquals("id", compiled.at("/steps/4/config/mappings/0/target").asText());
        assertEquals(Arrays.asList("id", "name"), names(compiled.get("outputFields")));
        // The inlined graph is a plain graph and carries no SUBFLOW node.
        JsonNode expanded = compiled.get("expandedDefinition");
        assertNotNull(expanded);
        for (JsonNode node : expanded.get("nodes")) assertNotEquals("SUBFLOW", node.get("kind").asText());
        assertEquals(1, compiled.get("subflowRefs").size());
        assertEquals(INNER_FLOW, compiled.at("/subflowRefs/0/flowId").asText());
        assertEquals(3, compiled.at("/subflowRefs/0/versionNo").asLong());
        assertEquals(HASH_A, compiled.at("/subflowRefs/0/snapshotHash").asText());
        // The referenced file and sink are not copied: only the outer source and sink stay bound.
        assertEquals(1, count(expanded, "FILE_SOURCE"));
        assertEquals(1, count(expanded, "JDBC_SINK"));
    }

    @Test void capabilityIsV5AndExpansionIsDeterministic() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        ObjectNode graph = EtlDagContract.validate(outerGraph());
        assertEquals("file-dag-v5", EtlDagPlanner.capability(graph));
        ObjectNode first = EtlDagPlanner.compile(graph, resolver);
        ObjectNode second = EtlDagPlanner.compile(graph, resolver);
        assertEquals(first.get("expandedDefinition"), second.get("expandedDefinition"));
        assertEquals(first.get("subflowRefs"), second.get("subflowRefs"));
        // A graph without SUBFLOW keeps the legacy plan and no inline keys.
        ObjectNode plain = EtlDagPlanner.compile(plainGraph(), resolver);
        assertNull(plain.get("expandedDefinition"));
        assertNull(plain.get("subflowRefs"));
        assertEquals("file-dag-v1", EtlDagPlanner.capability(EtlDagContract.validate(plainGraph())));
    }

    @Test void subflowWinsOverJoinInTheCapabilityFunction() {
        ObjectNode graph = outerGraph();
        ((ArrayNode) graph.get("nodes")).addObject().put("id", "jn").put("kind", "JOIN")
                .set("config", joinConfig());
        ObjectNode joinSource = ((ArrayNode) graph.get("nodes")).addObject().put("id", "join_src")
                .put("kind", "FILE_SOURCE");
        joinSource.putObject("config").put("assetId", "00000000-0000-8000-8000-000000000009")
                .put("format", "CSV").set("fields", innerFields());
        assertEquals("file-dag-v5", EtlDagPlanner.capability(graph));
    }

    // ---------- section 4.2 depth and cycles ----------

    @Test void depthThreePassesAndDepthFourIsRejected() {
        // outer SUBFLOW = 1, then each nested reference adds one: 1 -> 2 -> 3 still passes.
        Map<String, ObjectNode> three = new HashMap<String, ObjectNode>();
        three.put(OTHER_FLOW, wrapping(INNER_FLOW));
        three.put(INNER_FLOW, wrapping(THIRD_FLOW));
        three.put(THIRD_FLOW, innerChain());
        assertDoesNotThrow(() -> EtlDagPlanner.compile(outerGraph(OTHER_FLOW), resolver(three, HASH_A)));

        // One more level reaches depth 4, which the contract rejects.
        Map<String, ObjectNode> four = new HashMap<String, ObjectNode>();
        four.put(OTHER_FLOW, wrapping(INNER_FLOW));
        four.put(INNER_FLOW, wrapping(THIRD_FLOW));
        four.put(THIRD_FLOW, wrapping(FOURTH_FLOW));
        four.put(FOURTH_FLOW, innerChain());
        assertCode("ETL_SUBFLOW_DEPTH", () -> EtlDagPlanner.compile(outerGraph(OTHER_FLOW), resolver(four, HASH_A)));
    }

    @Test void selfReferenceAndTwoStepReferenceAreCycles() {
        Map<String, ObjectNode> self = new HashMap<String, ObjectNode>();
        self.put(OTHER_FLOW, wrapping(OTHER_FLOW));
        assertCode("ETL_SUBFLOW_CYCLE", () -> EtlDagPlanner.compile(outerGraph(OTHER_FLOW), resolver(self, HASH_A)));

        Map<String, ObjectNode> mutual = new HashMap<String, ObjectNode>();
        mutual.put(INNER_FLOW, wrapping(OTHER_FLOW));
        mutual.put(OTHER_FLOW, wrapping(INNER_FLOW));
        assertCode("ETL_SUBFLOW_CYCLE", () -> EtlDagPlanner.compile(outerGraph(INNER_FLOW), resolver(mutual, HASH_A)));
    }

    @Test void cycleIsReportedBeforeDepth() {
        // A self reference is a cycle even though repeating it also exceeds the depth budget.
        Map<String, ObjectNode> self = new HashMap<String, ObjectNode>();
        self.put(INNER_FLOW, wrapping(INNER_FLOW));
        assertCode("ETL_SUBFLOW_CYCLE", () -> EtlDagPlanner.compile(outerGraph(INNER_FLOW), resolver(self, HASH_A)));
    }

    @Test void theSameVersionOnTwoBranchesIsNotACycle() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "read_b").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "first").put("kind", "SUBFLOW").set("config", config());
        nodes.addObject().put("id", "second").put("kind", "SUBFLOW").set("config", config());
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "first", "in");
        edge(edges, "b", "read_b", "second", "in");
        edge(edges, "c", "first", "merge", "in0");
        edge(edges, "d", "second", "merge", "in1");
        edge(edges, "e", "merge", "write", "in");
        ObjectNode compiled = EtlDagPlanner.compile(graph, resolver(flows, HASH_A));
        // The same referenced version appears once in the frozen set even though two branches use it.
        assertEquals(1, compiled.get("subflowRefs").size());
        // Each branch keeps its own boundary MAP pair.
        List<String> expandedIds = new ArrayList<String>();
        for (JsonNode node : compiled.get("expandedDefinition").get("nodes")) {
            expandedIds.add(node.get("id").textValue());
        }
        assertTrue(expandedIds.contains("first__in"), expandedIds.toString());
        assertTrue(expandedIds.contains("first__out"), expandedIds.toString());
        assertTrue(expandedIds.contains("second__in"), expandedIds.toString());
        assertTrue(expandedIds.contains("second__out"), expandedIds.toString());
    }

    // ---------- section 3.1 reference set ----------

    @Test void refsAreDeduplicatedAndAscendingOnFlowAndVersion() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        flows.put(OTHER_FLOW, innerChain());
        Map<String, String> hashes = new HashMap<String, String>();
        hashes.put(INNER_FLOW + "@3", HASH_A);
        hashes.put(OTHER_FLOW + "@3", HASH_B);
        EtlSubflowContract.Resolver resolver = (flowId, versionNo) -> {
            ObjectNode definition = flows.get(flowId);
            if (definition == null || versionNo != 3L) return null;
            return new EtlSubflowContract.Resolved(definition.deepCopy(), hashes.get(flowId + "@3"));
        };
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "read_b").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "zeta").put("kind", "SUBFLOW").set("config", config().put("flowId", OTHER_FLOW));
        nodes.addObject().put("id", "alpha").put("kind", "SUBFLOW").set("config", config());
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "zeta", "in");
        edge(edges, "b", "read_b", "alpha", "in");
        edge(edges, "c", "zeta", "merge", "in0");
        edge(edges, "d", "alpha", "merge", "in1");
        edge(edges, "e", "merge", "write", "in");
        ObjectNode compiled = EtlDagPlanner.compile(graph, resolver);
        assertEquals(2, compiled.get("subflowRefs").size());
        // Ascending by flowId: INNER_FLOW sorts before OTHER_FLOW regardless of node ids.
        assertEquals(INNER_FLOW, compiled.at("/subflowRefs/0/flowId").asText());
        assertEquals(HASH_A, compiled.at("/subflowRefs/0/snapshotHash").asText());
        assertEquals(OTHER_FLOW, compiled.at("/subflowRefs/1/flowId").asText());
        assertEquals(HASH_B, compiled.at("/subflowRefs/1/snapshotHash").asText());
    }

    // ---------- section 3.2 staleness ----------

    @Test void aChangedReferencedHashIsStaleAfterPublication() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        ObjectNode snapshot = snapshot(outerGraph(), resolver(flows, HASH_A));
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot, resolver(flows, HASH_A)));
        // The referenced row is republished: the frozen triple no longer matches.
        assertCode("ETL_SUBFLOW_STALE", () -> EtlDagPlanner.validateSnapshot(snapshot, resolver(flows, HASH_B)));
    }

    @Test void aDeletedReferencedRowIsStaleAfterPublication() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        ObjectNode snapshot = snapshot(outerGraph(), resolver(flows, HASH_A));
        EtlSubflowContract.Resolver empty = resolver(new HashMap<String, ObjectNode>(), HASH_A);
        assertCode("ETL_SUBFLOW_STALE", () -> EtlDagPlanner.validateSnapshot(snapshot, empty));
    }

    @Test void tamperedExpandedDefinitionAndRefsAreRejected() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        ObjectNode snapshot = snapshot(outerGraph(), resolver);
        assertDoesNotThrow(() -> EtlDagPlanner.validateSnapshot(snapshot, resolver));

        // A changed inline graph is snapshot tampering, never a silently accepted plan.
        ObjectNode wrongExpanded = snapshot.deepCopy();
        ((ObjectNode) wrongExpanded.at("/expandedDefinition/nodes/2/config")).put("mappings", JSON.arrayNode()
                .addObject().put("source", "uid").put("target", "uid"));
        assertCode("ETL_CHAIN_SCHEMA_INVALID", () -> EtlDagPlanner.validateSnapshot(wrongExpanded, resolver));
        // A changed frozen triple is staleness against the live referenced row.
        ObjectNode wrongRef = snapshot.deepCopy();
        ((ObjectNode) wrongRef.at("/subflowRefs/0")).put("versionNo", 4);
        assertCode("ETL_SUBFLOW_STALE", () -> EtlDagPlanner.validateSnapshot(wrongRef, resolver));

        ObjectNode wrongHash = snapshot.deepCopy();
        ((ObjectNode) wrongHash.at("/subflowRefs/0")).put("snapshotHash", HASH_B);
        assertCode("ETL_SUBFLOW_STALE", () -> EtlDagPlanner.validateSnapshot(wrongHash, resolver));

        ObjectNode subflowInside = snapshot.deepCopy();
        ObjectNode injected = ((ArrayNode) subflowInside.at("/expandedDefinition/nodes")).addObject()
                .put("id", "nested").put("kind", "SUBFLOW");
        injected.set("config", config());
        assertCode("ETL_CHAIN_SCHEMA_INVALID", () -> EtlDagPlanner.validateSnapshot(subflowInside, resolver));

        ObjectNode missingExpanded = snapshot.deepCopy();
        missingExpanded.remove("expandedDefinition");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", () -> EtlDagPlanner.validateSnapshot(missingExpanded, resolver));

        ObjectNode missingRefs = snapshot.deepCopy();
        missingRefs.remove("subflowRefs");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", () -> EtlDagPlanner.validateSnapshot(missingRefs, resolver));

        ObjectNode extraKey = snapshot.deepCopy();
        extraKey.put("extra", true);
        assertCode("ETL_UNKNOWN_FIELD", () -> EtlDagPlanner.validateSnapshot(extraKey, resolver));

        ObjectNode tamperedPlan = snapshot.deepCopy();
        ((ObjectNode) tamperedPlan.at("/plan/steps/0/config/mappings/0")).put("target", "changed");
        assertCode("ETL_CHAIN_SCHEMA_INVALID", () -> EtlDagPlanner.validateSnapshot(tamperedPlan, resolver));
    }

    @Test void aV5SnapshotMustStillCarryTheOriginalOuterDefinition() {
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        EtlSubflowContract.Resolver resolver = resolver(flows, HASH_A);
        ObjectNode snapshot = snapshot(outerGraph(), resolver);
        // definition is the audit copy: replacing it with the inline graph drops the SUBFLOW node, so
        // the frozen capability no longer matches the derived one and the snapshot is refused.
        ObjectNode replaced = snapshot.deepCopy();
        replaced.set("definition", snapshot.get("expandedDefinition"));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlDagPlanner.validateSnapshot(replaced, resolver));
        // The inline graph alone can never derive v5, which is exactly why the audit copy is frozen.
        assertNotEquals("file-dag-v5", EtlDagPlanner.capability(snapshot.get("expandedDefinition")));    }

    @Test void withoutAResolverASubflowGraphIsNeverPublishedOrAccepted() {
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.compile(outerGraph()));
        Map<String, ObjectNode> flows = new HashMap<String, ObjectNode>();
        flows.put(INNER_FLOW, innerChain());
        ObjectNode snapshot = snapshot(outerGraph(), resolver(flows, HASH_A));
        assertCode("ETL_SUBFLOW_INVALID", () -> EtlDagPlanner.validateSnapshot(snapshot));
    }

    // ---------- fixtures ----------

    /** Outer graph: FILE_SOURCE -> MAP -> SUBFLOW -> JDBC_SINK, the smallest legal outer DAG. */
    static ObjectNode outerGraph() {
        return outerGraph(INNER_FLOW);
    }

    static ObjectNode outerGraph(String flowId) {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY").set("fields", sourceFields());
        ArrayNode mappings = nodes.addObject().put("id", "project").put("kind", "MAP")
                .putObject("config").putArray("mappings");
        mappings.addObject().put("source", "id").put("target", "id");
        mappings.addObject().put("source", "name").put("target", "name");
        nodes.addObject().put("id", "sub").put("kind", "SUBFLOW")
                .set("config", config().put("flowId", flowId));
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read", "project", "in");
        edge(edges, "b", "project", "sub", "in");
        edge(edges, "c", "sub", "write", "in");
        return graph;
    }

    /** A plain legacy DAG with no SUBFLOW, used to prove the six-key plan is untouched. */
    static ObjectNode plainGraph() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "read_a").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000001").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "read_b").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000002").put("format", "JSON_ARRAY").set("fields", sourceFields());
        nodes.addObject().put("id", "merge").put("kind", "UNION_ALL").putObject("config");
        nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "a", "read_a", "merge", "in0");
        edge(edges, "b", "read_b", "merge", "in1");
        edge(edges, "c", "merge", "write", "in");
        return graph;
    }

    /** Referenced flow: FILE_SOURCE -> MAP -> MAP -> JDBC_SINK over (uid, user_name). */
    static ObjectNode innerChain() {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "inner_read").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000003").put("format", "CSV").set("fields", innerFields());
        nodes.addObject().put("id", "normalize").put("kind", "MAP").putObject("config").set("mappings", identity(innerFields()));
        nodes.addObject().put("id", "recheck").put("kind", "MAP").putObject("config").set("mappings", identity(innerFields()));
        nodes.addObject().put("id", "inner_write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 3).put("schema", "public").put("table", "inner_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "ia", "inner_read", "normalize", "in");
        edge(edges, "ib", "normalize", "recheck", "in");
        edge(edges, "ic", "recheck", "inner_write", "in");
        return graph;
    }

    /** A referenced flow whose single SUBFLOW points at {@code target}, used to build depth and cycles. */
    private static ObjectNode wrapping(String target) {
        ObjectNode graph = JSON.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "inner_read").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", "00000000-0000-8000-8000-000000000003").put("format", "CSV").set("fields", innerFields());
        nodes.addObject().put("id", "pre").put("kind", "MAP").putObject("config").set("mappings", identity(innerFields()));
        nodes.addObject().put("id", "nested").put("kind", "SUBFLOW")
                .set("config", nestedConfig().put("flowId", target));
        nodes.addObject().put("id", "inner_write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 3).put("schema", "public").put("table", "inner_rows");
        ArrayNode edges = graph.putArray("edges");
        edge(edges, "ia", "inner_read", "pre", "in");
        edge(edges, "ib", "pre", "nested", "in");
        edge(edges, "ic", "nested", "inner_write", "in");
        return graph;
    }

    /** A nested SUBFLOW over the (uid, user_name) schema, so a wrapper graph type-checks. */
    private static ObjectNode nestedConfig() {
        ObjectNode config = JSON.objectNode().put("flowId", INNER_FLOW).put("versionNo", 3);
        ArrayNode input = config.putArray("inputMap");
        input.addObject().put("outer", "uid").put("inner", "uid");
        input.addObject().put("outer", "user_name").put("inner", "user_name");
        ArrayNode output = config.putArray("outputMap");
        output.addObject().put("inner", "uid").put("outer", "uid");
        output.addObject().put("inner", "user_name").put("outer", "user_name");
        return config;
    }

    private static ArrayNode identity(ArrayNode fields) {
        ArrayNode mappings = JSON.arrayNode();
        for (JsonNode field : fields) {
            mappings.addObject().put("source", field.get("name").textValue()).put("target", field.get("name").textValue());
        }
        return mappings;
    }

    private static EtlSubflowContract.Resolver resolver(Map<String, ObjectNode> flows, String hash) {
        return (flowId, versionNo) -> {
            ObjectNode definition = flows.get(flowId);
            if (definition == null || versionNo != 3L) return null;
            return new EtlSubflowContract.Resolved(definition.deepCopy(), hash);
        };
    }

    /** Mirrors EtlJdbcCompiler.compileDag so the test freezes the same eight-key v5 snapshot shape. */
    static ObjectNode snapshot(ObjectNode definition, EtlSubflowContract.Resolver resolver) {
        ObjectNode graph = EtlDagContract.validate(definition);
        ObjectNode derived = EtlDagPlanner.compile(graph, resolver);
        ObjectNode snapshot = JSON.objectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlDagPlanner.capability(graph));
        snapshot.set("definition", graph);
        ObjectNode plan = snapshot.putObject("plan");
        ArrayNode sources = plan.putArray("sources");
        for (JsonNode node : graph.get("nodes")) {
            if (!"FILE_SOURCE".equals(node.get("kind").textValue())) continue;
            JsonNode config = node.get("config");
            sources.addObject().put("nodeId", node.get("id").textValue()).put("assetId", config.get("assetId").textValue())
                    .put("sizeBytes", 100).put("sha256", repeat('a', 64)).put("storageIdentity", repeat('b', 64))
                    .put("format", config.get("format").textValue()).set("fields", config.get("fields").deepCopy());
        }
        plan.set("sink", sink(graph));
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        plan.set("budgets", sinkConfig(graph));
        snapshot.set("expandedDefinition", derived.get("expandedDefinition"));
        snapshot.set("subflowRefs", derived.get("subflowRefs"));
        snapshot.putArray("connections").addObject().put("id", 2)
                .put("configurationHash", repeat('c', 64)).put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(repeat('d', 64));
        return snapshot;
    }

    private static ObjectNode sink(JsonNode graph) {
        ObjectNode sink = JSON.objectNode().put("nodeId", sinkNode(graph).get("id").textValue()).put("connectionId", 2)
                .put("configurationHash", repeat('c', 64)).put("dialect", "POSTGRESQL").put("catalog", "warehouse")
                .put("schema", "public").put("table", "output_rows").put("tableIdentity", repeat('d', 64))
                .put("serverIdentity", repeat('e', 64)).put("driverName", "PostgreSQL JDBC Driver")
                .put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        sink.putArray("columns");
        sink.putArray("primaryKeys");
        return sink;
    }

    private static JsonNode sinkNode(JsonNode graph) {
        for (JsonNode node : graph.get("nodes")) {
            if ("JDBC_SINK".equals(node.get("kind").textValue())) return node;
        }
        throw new IllegalStateException("no sink");
    }

    private static JsonNode sinkConfig(JsonNode graph) {
        return sinkNode(graph).get("config").deepCopy();
    }

    static ObjectNode config() {
        ObjectNode config = JSON.objectNode().put("flowId", INNER_FLOW).put("versionNo", 3);
        ArrayNode input = config.putArray("inputMap");
        input.addObject().put("outer", "id").put("inner", "uid");
        input.addObject().put("outer", "name").put("inner", "user_name");
        ArrayNode output = config.putArray("outputMap");
        output.addObject().put("inner", "uid").put("outer", "id");
        output.addObject().put("inner", "user_name").put("outer", "name");
        return config;
    }

    private static ObjectNode joinConfig() {
        ObjectNode config = JSON.objectNode().put("type", "INNER");
        config.putArray("keys").addObject().put("left", "id").put("right", "uid");
        return config;
    }

    static ArrayNode sourceFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "name").put("type", "STRING").put("nullable", true).put("maxLength", 50);
        return fields;
    }

    static ArrayNode innerFields() {
        ArrayNode fields = JSON.arrayNode();
        fields.addObject().put("name", "uid").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "user_name").put("type", "STRING").put("nullable", true).put("maxLength", 50);
        return fields;
    }

    private static int count(JsonNode graph, String kind) {
        int total = 0;
        for (JsonNode node : graph.get("nodes")) if (kind.equals(node.get("kind").textValue())) total++;
        return total;
    }

    private static List<String> names(JsonNode fields) {
        List<String> names = new ArrayList<String>();
        for (JsonNode field : fields) names.add(field.get("name").textValue());
        return names;
    }

    private static ObjectNode with(ObjectNode source, java.util.function.Consumer<ObjectNode> change) {
        ObjectNode copy = source.deepCopy();
        change.accept(copy);
        return copy;
    }

    /** Shared with EtlDagPlannerTest so both suites freeze the same referenced flow identity. */
    static String hash(char value) {
        return repeat(value, 64);
    }

    static String innerFlowId() {
        return INNER_FLOW;
    }

    private static void edge(ArrayNode edges, String id, String from, String to, String port) {
        edges.addObject().put("id", id).put("source", from).put("sourcePort", "out").put("target", to).put("targetPort", port);
    }

    private static String repeat(char value, int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(EtlGraphContract.ContractException.class, action).getCode());
    }
}
