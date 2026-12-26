package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sqlmanager.service.etl.EtlGraphContract.*;

final class EtlDagPlanner {
    static final String CAPABILITY = "file-dag-v1";
    static final String STRING_CAPABILITY = "file-dag-v2";
    static final String LOOKUP_CAPABILITY = "file-dag-v3";
    static final String JOIN_CAPABILITY = "file-dag-v4";
    static final String SUBFLOW_CAPABILITY = EtlSubflowContract.CAPABILITY;
    /** EXP-11D: two to four JDBC sinks committed serially, one transaction each. */
    static final String MULTI_SINK_CAPABILITY = "file-dag-v6";
    /** P3: conditional branching (ROUTE) and/or outbound MQ/HTTP sinks. */
    static final String ROUTE_OUTBOUND_CAPABILITY = "file-dag-v7";
    static final int SNAPSHOT_BYTES = 1048576;
    private static final int MAX_STEPS = 30;

    private EtlDagPlanner() { }

    static boolean supports(String capability) {
        return CAPABILITY.equals(capability) || STRING_CAPABILITY.equals(capability)
                || LOOKUP_CAPABILITY.equals(capability) || JOIN_CAPABILITY.equals(capability)
                || SUBFLOW_CAPABILITY.equals(capability) || MULTI_SINK_CAPABILITY.equals(capability)
                || ROUTE_OUTBOUND_CAPABILITY.equals(capability);
    }

    /**
     * Frozen graph-only derivation; P3 (ROUTE / outbound sinks) wins over multi-JDBC-sink, which
     * wins over SUBFLOW, JOIN, LOOKUP, STRING.
     */
    static String capability(JsonNode graph) {
        boolean routeOrOutbound = EtlRouteOutboundContract.triggersV7(graph.get("nodes"));
        boolean subflow = false;
        boolean lookup = false;
        boolean join = false;
        boolean string = false;
        int sinks = 0;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("JDBC_SINK".equals(kind)) sinks++;
            else if (EtlSubflowContract.CAPABILITY_KIND.equals(kind)) subflow = true;
            else if ("JOIN".equals(kind)) join = true;
            else if ("LOOKUP".equals(kind)) lookup = true;
            else if ("STRING".equals(kind)) string = true;
        }
        if (routeOrOutbound) return ROUTE_OUTBOUND_CAPABILITY;
        if (sinks >= 2) return MULTI_SINK_CAPABILITY;
        if (subflow) return SUBFLOW_CAPABILITY;
        if (join) return JOIN_CAPABILITY;
        if (lookup) return LOOKUP_CAPABILITY;
        if (string) return STRING_CAPABILITY;
        return CAPABILITY;
    }

    /**
     * Contract section 6: without a resolver a SUBFLOW graph cannot be inlined, so it is rejected
     * rather than published with an incomplete plan.
     */
    static ObjectNode compile(JsonNode definition) {
        return compile(definition, null, null);
    }

    /** Publication-time compile: inlines every SUBFLOW and freezes the reference set. */
    static ObjectNode compile(JsonNode definition, EtlSubflowContract.Resolver resolver) {
        return compile(definition, resolver, null);
    }

    /** Publication-time compile with pre-inspected frozen sources (required when DAG contains JDBC_SOURCE). */
    static ObjectNode compile(JsonNode definition, EtlSubflowContract.Resolver resolver, Map<String, JsonNode> frozenSources) {
        ObjectNode graph = EtlDagContract.validate(definition);
        if (resolver == null && SUBFLOW_CAPABILITY.equals(capability(graph))) throw invalid("ETL_SUBFLOW_INVALID");
        EtlSubflowContract.Expansion expansion = resolver == null
                ? null : EtlSubflowContract.expand(graph, resolver, EtlSubflowContract.Mode.PUBLISH);
        ObjectNode result = expansion == null ? derivePlain(graph, frozenSources) : deriveExpanded(expansion, graph, frozenSources);
        if (result.get("steps").size() > MAX_STEPS) {
            String cap = capability(graph);
            throw invalid((MULTI_SINK_CAPABILITY.equals(cap) || ROUTE_OUTBOUND_CAPABILITY.equals(cap))
                    ? "ETL_CHAIN_SCHEMA_INVALID" : "ETL_SUBFLOW_INVALID");
        }
        return result;
    }

    /** Step derivation for an already-expanded plain graph; no SUBFLOW node may remain. */
    static ObjectNode derivePlain(ObjectNode graph) {
        return derivePlain(graph, null);
    }

    static ObjectNode derivePlain(ObjectNode graph, Map<String, JsonNode> frozenSources) {
        return derivePlain(graph, frozenSources, EtlDagContract.Validation.PUBLICATION);
    }

    private static ObjectNode derivePlain(ObjectNode graph, Map<String, JsonNode> frozenSources,
                                          EtlDagContract.Validation validation) {
        for (JsonNode node : graph.get("nodes")) {
            if (EtlSubflowContract.CAPABILITY_KIND.equals(node.get("kind").textValue())) {
                throw invalid("ETL_SUBFLOW_INVALID");
            }
        }
        return derive(graph, null, frozenSources, validation);
    }

    private static ObjectNode deriveExpanded(EtlSubflowContract.Expansion expansion, ObjectNode outer, Map<String, JsonNode> frozenSources) {
        ObjectNode result = derive(expansion.graph, expansion, frozenSources, EtlDagContract.Validation.PUBLICATION);
        ObjectNode plan = JsonNodeFactory.instance.objectNode();
        plan.set("steps", result.get("steps"));
        plan.set("outputFields", result.get("outputFields"));
        plan.set("expandedDefinition", expansion.graph);
        plan.set("subflowRefs", expansion.refs);
        return plan;
    }

    private static ObjectNode derive(ObjectNode graph, EtlSubflowContract.Expansion expansion,
                                     Map<String, JsonNode> frozenSources, EtlDagContract.Validation validation) {
        // Port-aware parents: LOOKUP splits main/lookup, JOIN splits left/right, and
        // UNION_ALL keeps its existing in0..in7 ordering.
        Map<String, Map<String, String>> parents = new HashMap<String, Map<String, String>>();
        for (JsonNode node : graph.get("nodes")) parents.put(node.get("id").textValue(), new LinkedHashMap<String, String>());
        for (JsonNode edge : graph.get("edges")) {
            parents.get(edge.get("target").textValue())
                    .put(edge.get("targetPort").textValue(), edge.get("source").textValue());
        }
        Map<String, ArrayNode> outputs = new HashMap<String, ArrayNode>();
        ArrayNode steps = JsonNodeFactory.instance.arrayNode();
        Map<String, ArrayNode> sinkFields = new TreeMap<String, ArrayNode>();
        Map<String, String> sinkKinds = new TreeMap<String, String>();
        int maximum = 0;
        int outboundMaximum = 0;
        for (JsonNode node : graph.get("nodes")) {
            String k = node.get("kind").textValue();
            if ("JDBC_SINK".equals(k) || "FILE_SINK".equals(k)) {
                maximum = Math.max(maximum, (int) integer(node.get("config"), "maxValueBytes", 1, 1048576));
            } else if (EtlRouteOutboundContract.isOutboundSink(k)) {
                outboundMaximum = Math.max(outboundMaximum, (int) integer(node.get("config"), "maxValueBytes", 1024, 1048576));
            }
        }
        // Old all-outbound snapshots compiled literals with a 1 MiB fallback. Preserve history reads.
        if (maximum == 0 && validation == EtlDagContract.Validation.HISTORY_READ) maximum = 1048576;
        maximum = Math.max(maximum, outboundMaximum);
        for (JsonNode node : EtlDagContract.topological(graph)) {
            String id = node.get("id").textValue();
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind)) {
                outputs.put(id, EtlFileSchema.validateFields(node.get("config").get("fields")).deepCopy());
                continue;
            }
            if ("JDBC_SOURCE".equals(kind)) {
                JsonNode frozen = frozenSources == null ? null : frozenSources.get(id);
                if (frozen == null) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                outputs.put(id, EtlChainPlanner.jdbcFields(frozen));
                continue;
            }
            Map<String, String> incoming = parents.get(id);
            ArrayNode input;
            ArrayNode secondary = null;
            if ("LOOKUP".equals(kind)) {
                input = outputs.get(incoming.get("main"));
                secondary = outputs.get(incoming.get("lookup"));
            } else if ("JOIN".equals(kind)) {
                input = outputs.get(incoming.get("left"));
                secondary = outputs.get(incoming.get("right"));
            } else if ("UNION_ALL".equals(kind)) {
                input = outputs.get(incoming.get("in0"));
            } else {
                input = outputs.get(incoming.get("in"));
            }
            if (EtlRouteOutboundContract.isAnySink(kind)) {
                // EXP-11D & P3: every sink is frozen with its own input schema; the global step
                // list covers every non-sink node exactly once.
                sinkFields.put(id, input.deepCopy());
                sinkKinds.put(id, kind);
                continue;
            }
            ObjectNode step;
            if ("UNION_ALL".equals(kind)) {
                for (String parent : incoming.values()) {
                    if (!EtlChainPlanner.same(input, outputs.get(parent))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("outputFields", input.deepCopy());
            } else if (EtlRouteOutboundContract.isRoute(kind)) {
                EtlRouteOutboundContract.validateRouteAgainstSchema(id, node.get("config"), input, maximum);
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("outputFields", input.deepCopy());
            } else if ("LOOKUP".equals(kind)) {
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("lookupFields", secondary.deepCopy());
                step.set("outputFields", EtlLookupJoinContract.outputFields("LOOKUP", node.get("config"), input, secondary));
            } else if ("JOIN".equals(kind)) {
                step = JsonNodeFactory.instance.objectNode().put("nodeId", id).put("kind", kind);
                step.set("config", node.get("config").deepCopy());
                step.set("inputFields", input.deepCopy());
                step.set("rightFields", secondary.deepCopy());
                step.set("outputFields", EtlLookupJoinContract.outputFields("JOIN", node.get("config"), input, secondary));
            } else {
                boolean boundary = expansion != null && expansion.isBoundary(id);
                if (input == null) throw invalid(boundary ? "ETL_SUBFLOW_INVALID" : "ETL_CHAIN_SCHEMA_INVALID");
                if (boundary) {
                    // A missing outer field or a mismatched declaration is a SUBFLOW config problem.
                    try {
                        step = EtlChainPlanner.step(node, input, maximum);
                    } catch (EtlGraphContract.ContractException failure) {
                        throw invalid("ETL_SUBFLOW_INVALID");
                    }
                } else step = EtlChainPlanner.step(node, input, maximum);
            }
            // Section 2.2: a boundary MAP must reproduce the referenced declaration exactly.
            if (expansion != null) expansion.checkBoundary(id, step);
            outputs.put(id, ((ArrayNode) step.get("outputFields")).deepCopy());
            steps.add(step);
        }
        if (sinkFields.isEmpty()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        boolean routeOutbound = ROUTE_OUTBOUND_CAPABILITY.equals(capability(graph));
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.set("steps", steps);
        if (!routeOutbound && sinkFields.size() == 1) {
            result.set("outputFields", sinkFields.values().iterator().next());
        } else {
            // v6/v7 plan.steps shows the shared topology; plan.sinks carries the per-sink freeze.
            ArrayNode sinks = result.putArray("sinks");
            for (Map.Entry<String, ArrayNode> sink : sinkFields.entrySet()) {
                ObjectNode entry = sinks.addObject().put("nodeId", sink.getKey());
                if (routeOutbound) entry.put("kind", sinkKinds.get(sink.getKey()));
                entry.set("outputFields", sink.getValue());
            }
        }
        return result;
    }

    static void validateSnapshot(JsonNode snapshot) {
        validateSnapshot(snapshot, null);
    }

    /**
     * Contract section 3.2: publication and every run start re-query each referenced row, so a changed
     * or deleted version surfaces as {@code ETL_SUBFLOW_STALE} instead of executing a stale inline plan.
     */
    static void validateSnapshot(JsonNode snapshot, EtlSubflowContract.Resolver resolver) {
        validateSnapshot(snapshot, resolver, EtlDagContract.Validation.REPLAY);
    }

    static void validateSnapshot(JsonNode snapshot, EtlSubflowContract.Resolver resolver,
                                 EtlDagContract.Validation validation) {
        String capability = text(snapshot, "capabilityVersion", 64, false);
        boolean subflow = SUBFLOW_CAPABILITY.equals(capability);
        boolean multiSink = MULTI_SINK_CAPABILITY.equals(capability);
        boolean routeOutbound = ROUTE_OUTBOUND_CAPABILITY.equals(capability);
        if (subflow) {
            fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys",
                    "expandedDefinition", "subflowRefs");
        } else {
            fields(snapshot, "protocolVersion", "capabilityVersion", "definition", "plan", "connections", "targetKeys");
        }
        integer(snapshot, "protocolVersion", 2, 2);
        if (snapshot.size() != (subflow ? 8 : 6) || !supports(capability)
                || snapshot.toString().getBytes(StandardCharsets.UTF_8).length > SNAPSHOT_BYTES) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode graph = EtlDagContract.validate(snapshot.get("definition"), validation);
        if (!capability(graph).equals(capability)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        ObjectNode derived;
        ObjectNode stepGraph = graph;
        if (subflow) {
            if (resolver == null) throw invalid("ETL_SUBFLOW_INVALID");
            EtlSubflowContract.Expansion expansion =
                    EtlSubflowContract.expand(graph, resolver, EtlSubflowContract.Mode.REPLAY);
            if (expansion == null) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            // A changed or removed referenced row makes the frozen triple set disagree first.
            if (!EtlChainPlanner.same(expansion.refs, snapshot.get("subflowRefs"))) throw invalid("ETL_SUBFLOW_STALE");
            EtlSubflowContract.validateRefs(snapshot.get("subflowRefs"));
            JsonNode expanded = snapshot.get("expandedDefinition");
            if (expanded == null || !expanded.isObject()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            for (JsonNode node : expanded.path("nodes")) {
                if (EtlSubflowContract.CAPABILITY_KIND.equals(node.path("kind").asText())) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
            }
            ObjectNode frozenExpanded;
            try {
                frozenExpanded = EtlDagContract.validateExpanded(expanded);
            } catch (EtlGraphContract.ContractException unsafe) {
                // Section 3.2: a frozen inline graph that no longer validates is treated as tampering.
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            if (!EtlChainPlanner.same(expansion.graph, frozenExpanded)) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            derived = deriveExpanded(expansion, graph, null);
            if (derived.get("steps").size() > MAX_STEPS) throw invalid("ETL_SUBFLOW_INVALID");
            stepGraph = frozenExpanded;
        } else {
            Map<String, JsonNode> frozenSources = null;
            if (routeOutbound) {
                JsonNode planSources = snapshot.path("plan").path("sources");
                if (planSources.isArray()) {
                    frozenSources = new HashMap<String, JsonNode>();
                    for (JsonNode s : planSources) {
                        if (s.isObject() && s.has("nodeId") && s.get("nodeId").isTextual()) {
                            frozenSources.put(s.get("nodeId").textValue(), s);
                        }
                    }
                }
            }
            derived = derivePlain(graph, frozenSources, validation);
        }
        JsonNode plan = snapshot.get("plan");
        Map<String, JsonNode> sources = new TreeMap<String, JsonNode>();
        Map<String, JsonNode> sinkNodes = new TreeMap<String, JsonNode>();
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if (routeOutbound ? EtlRouteOutboundContract.isAnySource(kind) : "FILE_SOURCE".equals(kind)) {
                sources.put(node.get("id").textValue(), node);
            }
            if (EtlRouteOutboundContract.isAnySink(kind)) sinkNodes.put(node.get("id").textValue(), node);
        }
        if (routeOutbound) {
            validateRouteOutboundSnapshot(snapshot, graph, derived, plan, sources, sinkNodes, validation);
            return;
        }
        if (multiSink) {
            validateMultiSinkSnapshot(snapshot, graph, derived, plan, sources, sinkNodes);
            return;
        }
        fields(plan, "sources", "sink", "steps", "outputFields", "mappings", "budgets");
        if (plan.size() != 6 || !EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !EtlChainPlanner.same(derived.get("outputFields"), plan.get("outputFields"))
                || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(derived.get("outputFields")), plan.get("mappings"))) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        // plan.sources / plan.sink stay bound to the outer file source and the single outer sink.
        JsonNode sinkNode = sinkNodes.isEmpty() ? null : sinkNodes.values().iterator().next();
        JsonNode frozen = plan.get("sources");
        if (frozen == null || !frozen.isArray() || frozen.size() != sources.size()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String previous = "";
        for (JsonNode source : frozen) {
            fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            String id = text(source, "nodeId", 128, false);
            JsonNode node = sources.remove(id);
            if (source.size() != 7 || node == null || previous.compareTo(id) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previous = id;
            for (String key : Arrays.asList("assetId", "format", "fields")) {
                if (!EtlChainPlanner.same(node.get("config").get(key), source.get(key))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            integer(source, "sizeBytes", 1, 67108864);
            if (!text(source, "sha256", 64, false).matches("[0-9a-f]{64}")
                    || !text(source, "storageIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode sink = plan.get("sink");
        fields(sink, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table", "tableIdentity",
                "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns", "primaryKeys");
        if (sink.size() != 14 || sinkNode == null || !sinkNode.get("id").equals(sink.get("nodeId"))
                || !EtlChainPlanner.same(sinkNode.get("config"), plan.get("budgets"))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        Map<Long, String> refs = new LinkedHashMap<Long, String>();
        EtlChainPlanner.bindTable(sink, sinkNode, refs);
        JsonNode connections = snapshot.get("connections");
        JsonNode targets = snapshot.get("targetKeys");
        if (connections == null || !connections.isArray() || connections.size() != 1
                || targets == null || !targets.isArray() || targets.size() != 1) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        JsonNode ref = connections.get(0);
        fields(ref, "id", "configurationHash", "credentialRef");
        long id = integer(ref, "id", 1, Long.MAX_VALUE);
        if (ref.size() != 3 || !refs.containsKey(id) || !refs.get(id).equals(text(ref, "configurationHash", 64, false))
                || !("datasource:" + id).equals(text(ref, "credentialRef", 64, false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String identity = text(sink, "tableIdentity", 64, false);
        if (!identity.matches("[0-9a-f]{64}") || !targets.get(0).isTextual()
                || !identity.equals(targets.get(0).textValue())) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
    }

    /**
     * EXP-11D section 1: a v6 plan is exactly {@code sources,steps,sinks}. Every sink is frozen with
     * the seventeen keys the planner derived, in ascending nodeId order, and the snapshot's single
     * connection and target-key list must agree with all of them.
     */
    private static void validateMultiSinkSnapshot(JsonNode snapshot, JsonNode graph, JsonNode derived, JsonNode plan,
                                                  Map<String, JsonNode> sources, Map<String, JsonNode> sinkNodes) {
        fields(plan, "sources", "steps", "sinks");
        if (plan.size() != 3 || !EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !plan.get("sinks").isArray() || !plan.get("sources").isArray()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode frozen = plan.get("sources");
        if (frozen.size() != sources.size()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        String previous = "";
        for (JsonNode source : frozen) {
            fields(source, "nodeId", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
            String id = text(source, "nodeId", 128, false);
            JsonNode node = sources.remove(id);
            if (source.size() != 7 || node == null || previous.compareTo(id) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previous = id;
            for (String key : Arrays.asList("assetId", "format", "fields")) {
                if (!EtlChainPlanner.same(node.get("config").get(key), source.get(key))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            integer(source, "sizeBytes", 1, 67108864);
            if (!text(source, "sha256", 64, false).matches("[0-9a-f]{64}")
                    || !text(source, "storageIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode sinks = plan.get("sinks");
        JsonNode expected = derived.get("sinks");
        if (sinks.size() < 2 || sinks.size() > EtlDagContract.MAX_SINKS || expected == null
                || expected.size() != sinks.size() || sinkNodes.size() != sinks.size()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        Map<Long, String> refs = new LinkedHashMap<Long, String>();
        List<String> identities = new ArrayList<String>();
        String previousSink = "";
        int index = 0;
        for (JsonNode sink : sinks) {
            fields(sink, "nodeId", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table", "tableIdentity",
                    "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns", "primaryKeys",
                    "outputFields", "mappings", "budgets");
            String nodeId = text(sink, "nodeId", 128, false);
            JsonNode sinkNode = sinkNodes.get(nodeId);
            if (sink.size() != 17 || sinkNode == null || previousSink.compareTo(nodeId) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previousSink = nodeId;
            JsonNode frozenSink = expected.get(index++);
            if (!nodeId.equals(text(frozenSink, "nodeId", 128, false))
                    || !EtlChainPlanner.same(frozenSink.get("outputFields"), sink.get("outputFields"))
                    || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(sink.get("outputFields")), sink.get("mappings"))
                    || !EtlChainPlanner.same(sinkNode.get("config"), sink.get("budgets"))) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            EtlChainPlanner.bindTable(sink, sinkNode, refs);
            String identity = text(sink, "tableIdentity", 64, false);
            if (!identity.matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            identities.add(identity);
        }
        JsonNode connections = snapshot.get("connections");
        JsonNode targets = snapshot.get("targetKeys");
        if (connections == null || !connections.isArray() || connections.size() != 1
                || targets == null || !targets.isArray() || targets.size() != identities.size()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode ref = connections.get(0);
        fields(ref, "id", "configurationHash", "credentialRef");
        long id = integer(ref, "id", 1, Long.MAX_VALUE);
        if (ref.size() != 3 || !refs.containsKey(id) || !refs.get(id).equals(text(ref, "configurationHash", 64, false))
                || !("datasource:" + id).equals(text(ref, "credentialRef", 64, false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        for (JsonNode sink : sinks) {
            if (integer(sink, "connectionId", 1, Long.MAX_VALUE) != id) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        for (int i = 0; i < identities.size(); i++) {
            if (!targets.get(i).isTextual() || !identities.get(i).equals(targets.get(i).textValue())) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
    }

    // EtlGraphContract.config has already checked the bounded ValidationQueryScope grammar.
    // Resolve only its column/literal pairs here, against the same frozen fields as the worker's
    // JdbcPredicate. Never execute the caller's predicate as SQL during publication or replay.
    private static final Pattern PREDICATE_TOKEN = Pattern.compile(
            "\\G\\s*([A-Za-z_][A-Za-z0-9_]*|'(?:''|[^'\\x00])*+'|[-+]?\\d+(?:\\.\\d+)?|<=|>=|<>|!=|[=<>(),])");

    private static void validateJdbcPredicate(String predicate, ArrayNode fields) {
        if (predicate.isEmpty()) return;
        Map<String, JsonNode> byName = new HashMap<>();
        for (JsonNode field : fields) byName.put(field.get("name").textValue(), field);
        Matcher matcher = PREDICATE_TOKEN.matcher(predicate);
        int end = 0;
        while (end < predicate.length()) {
            String name = nextToken(matcher);
            if (!"(".equals(name) && !")".equals(name) && !"AND".equalsIgnoreCase(name) && !"OR".equalsIgnoreCase(name)) {
                JsonNode field = byName.get(name);
                if (field == null) throw invalid("ETL_PREDICATE_UNSUPPORTED");
                String operator = nextToken(matcher);
                if ("IS".equalsIgnoreCase(operator)) {
                    if ("NOT".equalsIgnoreCase(nextToken(matcher))) nextToken(matcher);
                } else if ("IN".equalsIgnoreCase(operator)) {
                    nextToken(matcher); // opening parenthesis
                    do {
                        validatePredicateValue(field, nextToken(matcher));
                    } while (",".equals(nextToken(matcher)));
                } else {
                    validatePredicateValue(field, nextToken(matcher));
                    if ("BETWEEN".equalsIgnoreCase(operator)) {
                        nextToken(matcher); // AND
                        validatePredicateValue(field, nextToken(matcher));
                    }
                }
            }
            end = matcher.end();
        }
    }

    private static String nextToken(Matcher matcher) {
        if (!matcher.find()) throw invalid("ETL_PREDICATE_UNSUPPORTED");
        return matcher.group(1);
    }

    private static void validatePredicateValue(JsonNode field, String token) {
        String literal = token.startsWith("'") ? token.substring(1, token.length() - 1).replace("''", "'") : null;
        try {
            switch (field.get("type").textValue()) {
                case "INT64":
                    new BigDecimal(token).longValueExact();
                    return;
                case "DECIMAL":
                    BigDecimal decimal = new BigDecimal(token);
                    int digits = decimal.signum() == 0 ? 0 : Math.max(0, decimal.precision() - decimal.scale());
                    int scale = field.get("scale").intValue();
                    if (decimal.scale() <= scale && digits <= field.get("precision").intValue() - scale) return;
                    break;
                case "BOOLEAN":
                    if ("TRUE".equalsIgnoreCase(token) || "FALSE".equalsIgnoreCase(token)) return;
                    break;
                case "STRING": if (literal != null) return; break;
                case "DATE": if (literal != null) { LocalDate.parse(literal); return; } break;
                case "TIME": if (literal != null) { LocalTime.parse(literal); return; } break;
                case "LOCAL_DATETIME": if (literal != null) { LocalDateTime.parse(literal); return; } break;
                case "INSTANT": if (literal != null) { Instant.parse(literal); return; } break;
                default: break; // Binary predicates support IS [NOT] NULL only.
            }
        } catch (NumberFormatException | ArithmeticException | DateTimeException badLiteral) {
            throw invalid("ETL_PREDICATE_UNSUPPORTED");
        }
        throw invalid("ETL_PREDICATE_UNSUPPORTED");
    }

    /**
     * P3 (file-dag-v7): {@code plan} is {@code sources,steps,sinks}. Each sink carries its {@code kind}
     * ({@code JDBC_SINK} or one of the four outbound sinks) and frozen target identity; JDBC connections
     * may be empty when a flow emits purely to Kafka/MQ/HTTP.
     */
    private static void validateRouteOutboundSnapshot(JsonNode snapshot, JsonNode graph, JsonNode derived, JsonNode plan,
                                                      Map<String, JsonNode> sources, Map<String, JsonNode> sinkNodes,
                                                      EtlDagContract.Validation validation) {
        fields(plan, "sources", "steps", "sinks");
        if (plan.size() != 3 || !EtlChainPlanner.same(derived.get("steps"), plan.get("steps"))
                || !plan.get("sinks").isArray() || !plan.get("sources").isArray()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        JsonNode frozen = plan.get("sources");
        if (frozen.size() != sources.size()) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        Set<String> inputTables = new HashSet<>();
        Set<String> outputTables = new HashSet<>();
        Map<Long, String> refs = new TreeMap<Long, String>();
        String previous = "";
        for (JsonNode source : frozen) {
            String id = text(source, "nodeId", 128, false);
            JsonNode node = sources.remove(id);
            if (node == null || previous.compareTo(id) >= 0) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            previous = id;
            String sourceKind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(sourceKind)) {
                fields(source, "nodeId", "kind", "assetId", "sizeBytes", "sha256", "storageIdentity", "format", "fields");
                int expectedSize = source.has("kind") ? 8 : 7;
                if (source.size() != expectedSize
                        || (source.has("kind") && !"FILE_SOURCE".equals(text(source, "kind", 32, false)))) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                for (String key : Arrays.asList("assetId", "format", "fields")) {
                    if (!EtlChainPlanner.same(node.get("config").get(key), source.get(key))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                integer(source, "sizeBytes", 1, 67108864);
                if (!text(source, "sha256", 64, false).matches("[0-9a-f]{64}")
                        || !text(source, "storageIdentity", 64, false).matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            } else if ("HTTP_SOURCE".equals(sourceKind)) {
                if (!"HTTP_SOURCE".equals(text(source, "kind", 32, false))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                EtlHttpSourceContract.validate(node, source, ROUTE_OUTBOUND_CAPABILITY,
                        validation == EtlDagContract.Validation.HISTORY_READ);
            } else if ("JDBC_SOURCE".equals(sourceKind)) {
                fields(source, "nodeId", "kind", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table",
                        "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns",
                        "primaryKeys", "whereCondition");
                if (source.size() != 16 || !"JDBC_SOURCE".equals(text(source, "kind", 32, false))
                        || !source.has("whereCondition")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                EtlChainPlanner.bindTable(source, node, refs);
                String predicate = node.get("config").has("whereCondition")
                        ? node.get("config").get("whereCondition").textValue().trim() : "";
                if (!predicate.equals(text(source, "whereCondition", 1024, true))) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                String dialect = text(source, "dialect", 16, false);
                if (!EtlP5TransformContract.isSupportedJdbcDialect(dialect)
                        || !text(source, "tableIdentity", 64, false).matches("[0-9a-f]{64}")
                        || !text(source, "serverIdentity", 64, false).matches("[0-9a-f]{64}")) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                // Reading a historical definition still checks syntax and the exact frozen predicate
                // above. Column/type compatibility is required before publishing or running the scan.
                if (validation != EtlDagContract.Validation.HISTORY_READ) {
                    validateJdbcPredicate(predicate, EtlChainPlanner.jdbcFields(source));
                }
                inputTables.add(source.get("tableIdentity").textValue());
            } else {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
        JsonNode sinks = plan.get("sinks");
        JsonNode expected = derived.get("sinks");
        if (sinks.size() < 1 || sinks.size() > EtlRouteOutboundContract.MAX_V7_SINKS || expected == null
                || expected.size() != sinks.size() || sinkNodes.size() != sinks.size()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        List<String> identities = new ArrayList<String>();
        String previousSink = "";
        int index = 0;
        for (JsonNode sink : sinks) {
            String nodeId = text(sink, "nodeId", 128, false);
            String kind = text(sink, "kind", 32, false);
            JsonNode sinkNode = sinkNodes.get(nodeId);
            if (sinkNode == null || !kind.equals(sinkNode.get("kind").textValue())
                    || previousSink.compareTo(nodeId) >= 0) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            previousSink = nodeId;
            JsonNode frozenSink = expected.get(index++);
            if (!nodeId.equals(text(frozenSink, "nodeId", 128, false))
                    || !kind.equals(text(frozenSink, "kind", 32, false))
                    || !EtlChainPlanner.same(frozenSink.get("outputFields"), sink.get("outputFields"))
                    || !EtlChainPlanner.same(EtlChainPlanner.identityMappings(sink.get("outputFields")), sink.get("mappings"))) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
            if ("JDBC_SINK".equals(kind)) {
                fields(sink, "nodeId", "kind", "connectionId", "configurationHash", "dialect", "catalog", "schema", "table",
                        "tableIdentity", "serverIdentity", "driverName", "driverVersion", "serverMajorVersion", "columns",
                        "primaryKeys", "outputFields", "mappings", "budgets");
                if (sink.size() != 18 || !EtlChainPlanner.same(sinkNode.get("config"), sink.get("budgets"))) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                EtlChainPlanner.bindTable(sink, sinkNode, refs);
                String identity = text(sink, "tableIdentity", 64, false);
                if (!identity.matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                // Older v7 compilers allowed same-table bindings. Keep them readable, never executable.
                if (validation != EtlDagContract.Validation.HISTORY_READ && inputTables.contains(identity)) {
                    throw invalid("ETL_SOURCE_EQUALS_TARGET");
                }
                if (!outputTables.add(identity)) throw invalid("ETL_MULTI_SINK_DUPLICATE_TARGET");
                identities.add(identity);
            } else if ("FILE_SINK".equals(kind)) {
                fields(sink, "nodeId", "kind", "targetKey", "format", "storageIdentity", "outputFields", "mappings", "budgets");
                if (sink.size() != 8 || !EtlChainPlanner.same(sinkNode.get("config"), sink.get("budgets"))) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                String format = text(sink, "format", 16, false);
                EtlArtifactFormat.fromName(format);
                if (!format.equals(sinkNode.path("config").path("format").asText())) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                String storage = text(sink, "storageIdentity", 64, false);
                if (!storage.matches("[0-9a-f]{64}")) throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                String targetKey = text(sink, "targetKey", 64, false);
                String expectedKey = EtlFileOutputContract.targetKey(storage + "\n" + nodeId);
                if (!targetKey.matches("[0-9a-f]{64}") || !expectedKey.equals(targetKey)) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                identities.add(targetKey);
            } else if (EtlRouteOutboundContract.isOutboundSink(kind)) {
                fields(sink, "nodeId", "kind", "targetKey", "config", "outputFields", "mappings");
                if (sink.size() != 6 || !EtlChainPlanner.same(sinkNode.get("config"), sink.get("config"))) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                String targetKey = text(sink, "targetKey", 64, false);
                String expectedKey = EtlRouteOutboundContract.targetKey(kind, sinkNode.get("config"));
                if (!targetKey.matches("[0-9a-f]{64}") || !expectedKey.equals(targetKey)) {
                    throw invalid("ETL_CHAIN_SCHEMA_INVALID");
                }
                identities.add(targetKey);
            } else {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
        JsonNode connections = snapshot.get("connections");
        JsonNode targets = snapshot.get("targetKeys");
        if (connections == null || !connections.isArray() || connections.size() != refs.size()
                || targets == null || !targets.isArray() || targets.size() != identities.size()) {
            throw invalid("ETL_CHAIN_SCHEMA_INVALID");
        }
        int cIndex = 0;
        for (Map.Entry<Long, String> entry : refs.entrySet()) {
            JsonNode ref = connections.get(cIndex++);
            fields(ref, "id", "configurationHash", "credentialRef");
            long id = integer(ref, "id", 1, Long.MAX_VALUE);
            if (ref.size() != 3 || id != entry.getKey()
                    || !entry.getValue().equals(text(ref, "configurationHash", 64, false))
                    || !("datasource:" + id).equals(text(ref, "credentialRef", 64, false))) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
        for (int i = 0; i < identities.size(); i++) {
            if (!targets.get(i).isTextual() || !identities.get(i).equals(targets.get(i).textValue())) {
                throw invalid("ETL_CHAIN_SCHEMA_INVALID");
            }
        }
    }
}
