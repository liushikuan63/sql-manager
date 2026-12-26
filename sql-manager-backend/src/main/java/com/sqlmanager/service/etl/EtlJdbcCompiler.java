package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Component
public class EtlJdbcCompiler {
    public static final String CAPABILITY_VERSION = "jdbc-batch-v1";
    public static final String FILE_CAPABILITY_VERSION = "file-jdbc-v1";
    public static final String HTTP_CAPABILITY_VERSION = "http-jdbc-v1";
    public static final String CHAIN_CAPABILITY_VERSION = "file-chain-v1";
    public static final String STRING_CHAIN_CAPABILITY_VERSION = "file-chain-v2";
    public static final String NUMBER_CHAIN_CAPABILITY_VERSION = "file-chain-v3";
    public static final String JDBC_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v1";
    public static final String HTTP_CHAIN_CAPABILITY_VERSION = "http-chain-v1";
    public static final String JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v2";
    public static final String HTTP_EXTENDED_CHAIN_CAPABILITY_VERSION = "http-chain-v2";
    public static final String ADVANCED_CHAIN_CAPABILITY_VERSION = "file-chain-v4";
    public static final String HTTP_ADVANCED_CHAIN_CAPABILITY_VERSION = "http-chain-v3";
    public static final String JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v3";
    public static final String STATEFUL_CHAIN_CAPABILITY_VERSION = "file-chain-v5";
    public static final String HTTP_STATEFUL_CHAIN_CAPABILITY_VERSION = "http-chain-v4";
    public static final String JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v4";
    public static final String WATERMARK_JDBC_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v5-watermark-v1";
    public static final String UPSERT_JDBC_CHAIN_CAPABILITY_VERSION = "jdbc-chain-v6-upsert-v1";
    public static final String QUERY_JDBC_CHAIN_CAPABILITY_VERSION = "jdbc-query-chain-v1";
    public static final String QUERY_JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION = "jdbc-query-chain-v2";
    public static final String QUERY_JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION = "jdbc-query-chain-v3";
    public static final String QUERY_JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION = "jdbc-query-chain-v4";

    static boolean httpJdbcCapability(String capability) {
        return HTTP_CAPABILITY_VERSION.equals(EtlHttpRetryContract.baseCapability(capability));
    }

    static boolean httpChainCapability(String capability) {
        String base = EtlHttpRetryContract.baseCapability(capability);
        return HTTP_CHAIN_CAPABILITY_VERSION.equals(base) || HTTP_EXTENDED_CHAIN_CAPABILITY_VERSION.equals(base)
                || HTTP_ADVANCED_CHAIN_CAPABILITY_VERSION.equals(base)
                || HTTP_STATEFUL_CHAIN_CAPABILITY_VERSION.equals(base);
    }

    static boolean jdbcChainCapability(String capability) {
        capability = EtlQualityContract.baseCapability(capability);
        return queryChainCapability(capability)
                || JDBC_CHAIN_CAPABILITY_VERSION.equals(capability) || JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION.equals(capability)
                || JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION.equals(capability)
                || JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION.equals(capability)
                || WATERMARK_JDBC_CHAIN_CAPABILITY_VERSION.equals(capability)
                || UPSERT_JDBC_CHAIN_CAPABILITY_VERSION.equals(capability);
    }
    static boolean queryChainCapability(String capability) {
        String base = EtlQualityContract.baseCapability(capability);
        return QUERY_JDBC_CHAIN_CAPABILITY_VERSION.equals(base)
                || QUERY_JDBC_EXTENDED_CHAIN_CAPABILITY_VERSION.equals(base)
                || QUERY_JDBC_ADVANCED_CHAIN_CAPABILITY_VERSION.equals(base)
                || QUERY_JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION.equals(base);
    }

    static boolean fileChainCapability(String capability) {
        capability = EtlQualityContract.baseCapability(capability);
        return CHAIN_CAPABILITY_VERSION.equals(capability) || STRING_CHAIN_CAPABILITY_VERSION.equals(capability)
                || NUMBER_CHAIN_CAPABILITY_VERSION.equals(capability) || ADVANCED_CHAIN_CAPABILITY_VERSION.equals(capability)
                || STATEFUL_CHAIN_CAPABILITY_VERSION.equals(capability);
    }


    /** Trusted-snapshot derivation for the versioned cardinality expectation (EXP-10). */
    static boolean statefulChainCapability(String capability) {
        capability = EtlHttpRetryContract.baseCapability(capability);
        return STATEFUL_CHAIN_CAPABILITY_VERSION.equals(capability)
                || HTTP_STATEFUL_CHAIN_CAPABILITY_VERSION.equals(capability)
                || JDBC_STATEFUL_CHAIN_CAPABILITY_VERSION.equals(capability);
    }
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSourceMapper dataSources;
    private final JdbcConnectionFactory connections;
    private volatile com.sqlmanager.common.security.DataSourceCredentialResolver credentialResolver;
    private final RuntimeExecutionGate gate;
    private final EtlFileStore files;
    private final EtlHttpPolicy httpPolicy;
    private final EtlArtifactStore artifacts;

    public EtlJdbcCompiler(DataSourceMapper dataSources, JdbcConnectionFactory connections,
                           RuntimeExecutionGate gate, EtlFileStore files, EtlHttpPolicy httpPolicy) {
        this(dataSources, connections, gate, files, httpPolicy, new EtlArtifactStore(""));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EtlJdbcCompiler(DataSourceMapper dataSources, JdbcConnectionFactory connections,
                           RuntimeExecutionGate gate, EtlFileStore files, EtlHttpPolicy httpPolicy,
                           EtlArtifactStore artifacts) {
        this.dataSources = dataSources;
        this.connections = connections;
        this.gate = gate;
        this.files = files;
        this.httpPolicy = httpPolicy;
        this.artifacts = artifacts;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setCredentialResolver(com.sqlmanager.common.security.DataSourceCredentialResolver value) {
        this.credentialResolver = value;
    }

    public ObjectNode compile(JsonNode definition) {
        return compile(definition, (EtlSubflowContract.Resolver) null);
    }

    private static boolean sameDataSourceBinding(JsonNode source, JsonNode sink) {
        boolean sourceById = source.has("dataSourceId");
        boolean sinkById = sink.has("dataSourceId");
        if (sourceById != sinkById) return false;
        if (sourceById) return source.path("dataSourceId").asLong(-1L) == sink.path("dataSourceId").asLong(-2L);
        return source.has("dataSourceRef") && sink.has("dataSourceRef")
                && source.path("dataSourceRef").asText("").equals(sink.path("dataSourceRef").asText(""));
    }


    /**
     * EXP-11C: a SUBFLOW definition can only be published with a resolver, because the frozen snapshot
     * must carry the referenced version identity and the fully inlined graph.
     */
    public ObjectNode compile(JsonNode definition, EtlSubflowContract.Resolver resolver) {
        return compile(definition, resolver, new EtlTargetPlans(false));
    }

    ArrayNode tableReferences(JsonNode definition) {
        ArrayNode references = JSON.createArrayNode();
        for (JsonNode node : EtlGraphContract.validate(definition).path("nodes")) {
            String kind = node.path("kind").textValue();
            if (!"JDBC_SOURCE".equals(kind) && !"JDBC_SINK".equals(kind)) continue;
            JsonNode config = node.path("config");
            long id = EtlGraphContract.dataSource(config);
            if (id < 0) id = EtlEnvironmentBinding.resolve(dataSources, config.get("dataSourceRef").textValue()).getId();
            references.addObject().put("id", id);
        }
        return references;
    }

    public ObjectNode previewTarget(JsonNode definition, EtlSubflowContract.Resolver resolver, String nodeId) {
        EtlTargetPlans plans = new EtlTargetPlans(true);
        ObjectNode snapshot = compile(definition, resolver, plans);
        return plans.get(nodeId).view(snapshot);
    }

    public ObjectNode createTarget(JsonNode definition, EtlSubflowContract.Resolver resolver, String nodeId, String planHash) {
        return createTarget(definition, resolver, nodeId, planHash, key -> gate.assertReady());
    }

    ObjectNode createTarget(JsonNode definition, EtlSubflowContract.Resolver resolver, String nodeId, String planHash,
                            java.util.function.Consumer<String> checkReservation) {
        EtlTargetPlans plans = new EtlTargetPlans(true);
        ObjectNode snapshot = compile(definition, resolver, plans);
        EtlTargetPlans.Target target = plans.get(nodeId);
        if (!"BEFORE_PUBLISH".equals(target.mode)) throw failure(422, "ETL_TABLE_CREATION_INVALID");
        if (target.exists()) throw failure(409, "ETL_TABLE_ALREADY_EXISTS");
        ObjectNode view = target.view(snapshot);
        if (!view.get("planHash").textValue().equals(planHash)) throw failure(409, "ETL_TABLE_PLAN_CHANGED");
        createMissing(target, () -> checkReservation.accept(target.frozen.get("tableIdentity").textValue()));
        return view.put("exists", true).put("created", true);
    }

    /** Only the execution supervisor calls this after validating and reserving the entire published version. */
    void prepareTargets(JsonNode snapshot, EtlSubflowContract.Resolver resolver, boolean resuming, Runnable checkLease,
                        java.util.function.BiConsumer<String, String> receipt) {
        if (!EtlTargetPlans.automatic(snapshot)) return;
        checkLease.run();
        EtlTargetPlans plans = new EtlTargetPlans(false);
        ObjectNode actual = compile(snapshot.get("definition"), resolver, plans);
        // Reject drift in any branch before the first DDL, including a rebound datasource or upstream schema.
        if (!EtlGraphContract.canonical(snapshot).toString().equals(actual.toString())) {
            throw failure(409, "ETL_TABLE_PLAN_CHANGED");
        }
        // Never resume into a new empty target: the source predicate would omit all prior rows.
        // Check the whole plan before any branch can issue DDL.
        if (resuming) {
            for (EtlTargetPlans.Target target : plans.targets.values()) {
                if (!target.exists() && "ON_RUN".equals(target.mode)) {
                    checkLease.run();
                    receipt.accept(target.node.get("id").textValue(), "WATERMARK_BLOCKED");
                    throw failure(409, "ETL_WATERMARK_TARGET_MISSING");
                }
            }
        }
        for (EtlTargetPlans.Target target : plans.targets.values()) {
            if (!"ON_RUN".equals(target.mode)) continue;
            String node = target.node.get("id").textValue();
            if (target.exists()) {
                receipt.accept(node, "EXISTING");
                continue;
            }
            // Commit the intent first. Failure to record a verified outcome must remain visible
            // as UNCERTAIN, including after an interrupted process or a disconnected JDBC driver.
            createMissing(target, () -> {
                checkLease.run();
                receipt.accept(node, "UNCERTAIN");
            });
            receipt.accept(node, "CREATED");
        }
        checkLease.run();
    }

    private void createMissing(EtlTargetPlans.Target target, Runnable checkLease) {
        ObjectNode expected = target.frozen;
        long id = expected.get("connectionId").longValue();
        DataSource source = dataSources.selectById(id);
        if (source == null || Integer.valueOf(1).equals(source.getDeleted()) || !Long.valueOf(id).equals(source.getId())
                || !expected.get("configurationHash").textValue().equals(configurationHash(source))) {
            throw failure(409, "ETL_CONNECTION_CHANGED");
        }
        boolean sent = false;
        try {
            if (credentialResolver != null) credentialResolver.assertLegacySnapshotCredentialUnchanged(source);
            try (Connection connection = connections.getConnection(source)) {
                connection.setNetworkTimeout(Runnable::run, 10000);
                if (!connection.getAutoCommit() || connection.isReadOnly()) throw failure(422, "ETL_TABLE_CREATION_FAILED");
                if (!EtlTargetPlans.missing(connection, target.dialect, target.namespace, target.table)) {
                    throw failure(409, "ETL_TABLE_ALREADY_EXISTS");
                }
                ServerIdentity identity = serverIdentity(connection, target.dialect, target.namespace, target.table, true, true);
                if (!identity.tableIdentity.equals(expected.get("tableIdentity").textValue())
                        || !identity.serverIdentity.equals(expected.get("serverIdentity").textValue())
                        || connection.getMetaData().getDatabaseMajorVersion() != expected.get("serverMajorVersion").intValue()) {
                    throw failure(409, "ETL_TABLE_PLAN_CHANGED");
                }
                try (Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(15);
                    checkLease.run();
                    gate.assertReady();
                    sent = true;
                    // No IF NOT EXISTS: a concurrent creator must never be reported as our success.
                    statement.executeUpdate(target.ddl);
                }
            }
            ObjectNode created = inspect(target.node, true, new TreeMap<Long, String>());
            if (!EtlChainPlanner.same(expected, created)) throw failure(409, "ETL_TABLE_PLAN_CHANGED");
        } catch (Exception error) {
            if (sent) throw failure(503, "ETL_TABLE_CREATION_UNCERTAIN");
            if (error instanceof CompilationException) throw (CompilationException) error;
            if (error instanceof EtlFlowException) throw (EtlFlowException) error;
            throw failure(422, "ETL_TABLE_CREATION_FAILED");
        }
    }

    private ObjectNode compile(JsonNode definition, EtlSubflowContract.Resolver resolver, EtlTargetPlans plans) {
        gate.assertReady();
        ObjectNode graph = EtlGraphContract.validate(definition);
        if (graph.get("protocolVersion").intValue() == EtlChainContract.PROTOCOL_VERSION) {
            if (EtlRejectSnapshotContract.applies(graph)) {
                JsonNode source = null, target = null;
                for (JsonNode node : graph.get("nodes")) {
                    if ("FILE_SOURCE".equals(node.path("kind").asText())) source = node;
                    if ("JDBC_SINK".equals(node.path("kind").asText())) target = node;
                }
                ObjectNode inspected = inspectFile(source);
                String storage = artifacts.storageIdentity();
                ObjectNode sink = target == null ? null : inspectSink(target, new TreeMap<Long, String>(), plans,
                        () -> EtlTargetPlans.acceptedFields(graph, inspected));
                if (sink != null && !"MYSQL".equals(sink.path("dialect").asText())
                        && !"POSTGRESQL".equals(sink.path("dialect").asText())) {
                    throw failure(422, "ETL_CONNECTOR_UNAVAILABLE");
                }
                // The dedicated contract checks the accepted branch at compile and snapshot readback.
                ObjectNode snapshot = EtlRejectSnapshotContract.compile(definition, inspected, storage, sink);
                gate.assertReady();
                return snapshot;
            }
            return EtlDagContract.applies(graph) ? compileDag(definition, graph, resolver, plans) : compileChain(definition, graph, plans);
        }
        Map<String, JsonNode> nodes = new HashMap<>();
        for (JsonNode node : graph.withArray("nodes")) nodes.put(node.path("kind").asText(), node);
        Map<Long, String> references = new TreeMap<>();
        boolean fileSource = nodes.containsKey("FILE_SOURCE");
        boolean httpSource = nodes.containsKey("HTTP_SOURCE");
        ObjectNode source = fileSource ? inspectFile(nodes.get("FILE_SOURCE"))
                : httpSource ? inspectHttp(nodes.get("HTTP_SOURCE"))
                : inspect(nodes.get("JDBC_SOURCE"), false, references);
        if (nodes.get("JDBC_SOURCE") != null && nodes.get("JDBC_SOURCE").path("config").has("deleteFlagColumn")) {
            throw failure(422, "ETL_WRITE_MODE_UNAVAILABLE");
        }
        ArrayNode mappings = (ArrayNode) nodes.get("MAP").path("config").path("mappings");
        ObjectNode sink = inspectSink(nodes.get("JDBC_SINK"), references, plans,
                () -> EtlTargetPlans.mappedFields(source, mappings));
        if (fileSource || httpSource) {
            validateRecordMappings(source, sink, mappings);
        } else {
            if (source.path("tableIdentity").asText().equals(sink.path("tableIdentity").asText())) {
                throw failure(422, "ETL_SOURCE_EQUALS_TARGET");
            }
            validateMappings(source, sink, mappings);
            validatePredicate(source, nodes.get("JDBC_SOURCE").path("config"), mappings);
        }
        ObjectNode plan = JSON.createObjectNode();
        plan.set("source", source);
        plan.set("sink", sink);
        plan.set("mappings", mappings.deepCopy());
        plan.set("budgets", nodes.get("JDBC_SINK").path("config").deepCopy());
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", EtlGraphContract.PROTOCOL_VERSION)
                .put("capabilityVersion", fileSource ? FILE_CAPABILITY_VERSION
                        : httpSource ? EtlHttpRetryContract.capability(HTTP_CAPABILITY_VERSION, graph) : CAPABILITY_VERSION);
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode refs = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            refs.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        snapshot.putArray("targetKeys").add(sink.path("tableIdentity").asText());
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }

    private ObjectNode compileChain(JsonNode definition, ObjectNode graph, EtlTargetPlans plans) {
        if (EtlFileOutputContract.applies(graph)) return compileFileOutput(definition, graph);
        JsonNode sourceNode = null;
        JsonNode sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if ("FILE_SOURCE".equals(kind) || "HTTP_SOURCE".equals(kind) || "JDBC_SOURCE".equals(kind)) sourceNode = node;
            if ("JDBC_SINK".equals(kind)) sinkNode = node;
        }
        if (sourceNode == null || sinkNode == null) throw failure(422, "ETL_CHAIN_SCHEMA_INVALID");
        String sourceKind = sourceNode.get("kind").textValue();
        boolean querySource = "JDBC_SOURCE".equals(sourceKind)
                && "QUERY".equals(sourceNode.path("config").path("sourceMode").asText());
        Map<Long, String> references = new TreeMap<>();
        ObjectNode source = "FILE_SOURCE".equals(sourceKind) ? inspectFile(sourceNode)
                : "HTTP_SOURCE".equals(sourceKind) ? inspectHttp(sourceNode)
                : querySource ? inspectQuery(sourceNode, definition, references) : inspect(sourceNode, false, references);
        if ("JDBC_SOURCE".equals(sourceKind) && !querySource) {
            validatePredicate(source, sourceNode.get("config"),
                    EtlChainPlanner.identityMappings(EtlChainPlanner.jdbcFields(source)), true);
        }
        if (querySource) {
            if (!sameDataSourceBinding(sourceNode.path("config"), sinkNode.path("config"))) {
                throw failure(422, "ETL_QUERY_TOPOLOGY_UNSUPPORTED");
            }
            source.set("queryBudget", queryBudget(sinkNode.get("config")));
        }
        ObjectNode derived = EtlChainPlanner.compile(graph, source);
        ObjectNode sink = inspectSink(sinkNode, references, plans, () -> (ArrayNode) derived.get("outputFields"));
        if ("JDBC_SOURCE".equals(sourceKind) && !querySource
                && source.path("tableIdentity").asText().equals(sink.path("tableIdentity").asText())) {
            throw failure(422, "ETL_SOURCE_EQUALS_TARGET");
        }
        ArrayNode mappings = EtlChainPlanner.identityMappings(derived.get("outputFields"));
        ObjectNode output = JSON.createObjectNode();
        output.set("fields", derived.get("outputFields").deepCopy());
        String deleteFlagColumn = applyWriteMode(source, sink, mappings, sinkNode.get("config"), sourceNode.get("config"),
                derived.get("steps"));
        if (deleteFlagColumn != null) source.put("deleteFlagColumn", deleteFlagColumn);
        validateRecordMappings(output, sink, mappings);
        ObjectNode plan = JSON.createObjectNode();
        plan.set("source", source);
        plan.set("sink", sink);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", mappings);
        plan.set("budgets", sinkNode.get("config").deepCopy());
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", EtlChainContract.PROTOCOL_VERSION)
                .put("capabilityVersion", EtlChainPlanner.capability(graph));
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode refs = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            refs.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        snapshot.putArray("targetKeys").add(sink.get("tableIdentity").textValue());
        EtlChainPlanner.validateSnapshot(snapshot);
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }


    /**
     * EXP-11D section 1: a v6 plan freezes the shared topology once and one seventeen-key entry per
     * sink, in ascending nodeId order. All sinks share one connection and one target-key per sink.
     */
    private ObjectNode compileMultiSinkDag(JsonNode definition, ObjectNode graph, EtlSubflowContract.Resolver resolver, EtlTargetPlans plans) {
        ObjectNode derived = EtlDagPlanner.compile(graph, resolver);
        Map<String, JsonNode> inputs = new TreeMap<String, JsonNode>();
        Map<String, JsonNode> sinkNodes = new TreeMap<String, JsonNode>();
        for (JsonNode node : graph.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").textValue())) inputs.put(node.get("id").textValue(), node);
            if ("JDBC_SINK".equals(node.get("kind").textValue())) sinkNodes.put(node.get("id").textValue(), node);
        }
        Map<Long, String> references = new TreeMap<Long, String>();
        ObjectNode plan = JSON.createObjectNode();
        ArrayNode sources = plan.putArray("sources");
        for (JsonNode node : inputs.values()) sources.add(inspectFile(node));
        ArrayNode sinks = plan.putArray("sinks");
        java.util.List<String> identities = new java.util.ArrayList<String>();
        for (JsonNode derivedSink : derived.get("sinks")) {
            String nodeId = derivedSink.get("nodeId").textValue();
            JsonNode sinkNode = sinkNodes.get(nodeId);
            if (sinkNode == null) throw failure(422, "ETL_CHAIN_SCHEMA_INVALID");
            ArrayNode outputFields = (ArrayNode) derivedSink.get("outputFields");
            ObjectNode sink = inspectSink(sinkNode, references, plans, () -> outputFields);
            ArrayNode mappings = EtlChainPlanner.identityMappings(outputFields);
            ObjectNode output = JSON.createObjectNode();
            output.set("fields", outputFields.deepCopy());
            validateRecordMappings(output, sink, mappings);
            ObjectNode entry = sinks.addObject();
            for (java.util.Iterator<Map.Entry<String, JsonNode>> fields = sink.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                entry.set(field.getKey(), field.getValue().deepCopy());
            }
            entry.set("outputFields", outputFields.deepCopy());
            entry.set("mappings", mappings);
            entry.set("budgets", sinkNode.get("config").deepCopy());
            identities.add(sink.get("tableIdentity").textValue());
        }
        plan.set("steps", derived.get("steps"));
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlDagPlanner.MULTI_SINK_CAPABILITY);
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode refs = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            refs.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        ArrayNode targets = snapshot.putArray("targetKeys");
        for (String identity : identities) targets.add(identity);
        EtlDagPlanner.validateSnapshot(snapshot, resolver);
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }

    private ObjectNode compileFileOutput(JsonNode definition, ObjectNode graph) {
        JsonNode sourceNode = null;
        JsonNode sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            if ("FILE_SOURCE".equals(node.path("kind").asText())
                    || "HTTP_SOURCE".equals(node.path("kind").asText())
                    || "JDBC_SOURCE".equals(node.path("kind").asText())) sourceNode = node;
            if ("FILE_SINK".equals(node.path("kind").asText())) sinkNode = node;
        }
        if (sourceNode == null || sinkNode == null) throw failure(422, "ETL_FILE_OUTPUT_INVALID");
        String sourceKind = sourceNode.path("kind").textValue();
        Map<Long, String> references = new TreeMap<>();
        ObjectNode source = "HTTP_SOURCE".equals(sourceKind) ? inspectHttp(sourceNode)
                : "JDBC_SOURCE".equals(sourceKind) ? inspect(sourceNode, false, references) : inspectFile(sourceNode);
        if ("JDBC_SOURCE".equals(sourceKind)) {
            validatePredicate(source, sourceNode.get("config"),
                    EtlChainPlanner.identityMappings(EtlChainPlanner.jdbcFields(source)));
        }
        ObjectNode derived = EtlChainPlanner.compile(graph, source);
        String storage = artifacts.storageIdentity();
        EtlArtifactFormat format = EtlArtifactFormat.fromName(sinkNode.path("config").path("format").textValue());
        ObjectNode sink = JSON.createObjectNode().put("nodeId", sinkNode.get("id").textValue())
                .put("format", format.name()).put("storageIdentity", storage);
        ObjectNode plan = JSON.createObjectNode();
        plan.set("source", source);
        plan.set("sink", sink);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", EtlChainPlanner.identityMappings(derived.get("outputFields")));
        plan.set("budgets", sinkNode.get("config").deepCopy());
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", EtlChainContract.PROTOCOL_VERSION)
                .put("capabilityVersion", format.capability(sourceKind, graph));
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode connections = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            connections.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        snapshot.putArray("targetKeys").add(EtlFileOutputContract.targetKey(storage));
        EtlFileOutputContract.validateSnapshot(snapshot);
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }


    /**
     * P3 (file-dag-v7): freezes conditional ROUTE nodes and mixed JDBC / outbound MQ+HTTP sinks.
     */
    private ObjectNode compileRouteOutboundDag(JsonNode definition, ObjectNode graph, EtlSubflowContract.Resolver resolver, EtlTargetPlans plans) {
        Map<String, JsonNode> inputs = new TreeMap<String, JsonNode>();
        Map<String, JsonNode> sinkNodes = new TreeMap<String, JsonNode>();
        for (JsonNode node : graph.get("nodes")) {
            String kind = node.get("kind").textValue();
            if (EtlRouteOutboundContract.isAnySource(kind)) inputs.put(node.get("id").textValue(), node);
            if (EtlRouteOutboundContract.isAnySink(kind)) sinkNodes.put(node.get("id").textValue(), node);
        }
        Map<Long, String> references = new TreeMap<Long, String>();
        ObjectNode plan = JSON.createObjectNode();
        ArrayNode sources = plan.putArray("sources");
        Map<String, JsonNode> frozenSources = new LinkedHashMap<String, JsonNode>();
        for (Map.Entry<String, JsonNode> entry : inputs.entrySet()) {
            JsonNode node = entry.getValue();
            String sourceKind = node.get("kind").textValue();
            ObjectNode frozen;
            if ("FILE_SOURCE".equals(sourceKind)) {
                frozen = inspectFile(node);
            } else if ("HTTP_SOURCE".equals(sourceKind)) {
                frozen = inspectHttp(node).put("kind", "HTTP_SOURCE");
            } else if ("JDBC_SOURCE".equals(sourceKind)) {
                frozen = inspect(node, false, references);
                frozen.put("kind", "JDBC_SOURCE");
                String where = node.get("config").has("whereCondition")
                        ? node.get("config").get("whereCondition").textValue().trim() : "";
                frozen.put("whereCondition", where);
            } else {
                throw failure(422, "ETL_CHAIN_SCHEMA_INVALID");
            }
            sources.add(frozen);
            frozenSources.put(entry.getKey(), frozen);
        }
        ObjectNode derived = EtlDagPlanner.compile(graph, resolver, frozenSources);
        ArrayNode sinks = plan.putArray("sinks");
        java.util.List<String> identities = new java.util.ArrayList<String>();
        for (JsonNode derivedSink : derived.get("sinks")) {
            String nodeId = derivedSink.get("nodeId").textValue();
            String kind = derivedSink.get("kind").textValue();
            JsonNode sinkNode = sinkNodes.get(nodeId);
            if (sinkNode == null || !kind.equals(sinkNode.get("kind").textValue())) {
                throw failure(422, "ETL_CHAIN_SCHEMA_INVALID");
            }
            ArrayNode outputFields = (ArrayNode) derivedSink.get("outputFields");
            ArrayNode mappings = EtlChainPlanner.identityMappings(outputFields);
            if ("JDBC_SINK".equals(kind)) {
                ObjectNode sink = inspectSink(sinkNode, references, plans, () -> outputFields);
                ObjectNode output = JSON.createObjectNode();
                output.set("fields", outputFields.deepCopy());
                validateRecordMappings(output, sink, mappings);
                ObjectNode entry = sinks.addObject();
                entry.put("kind", kind);
                for (java.util.Iterator<Map.Entry<String, JsonNode>> fields = sink.fields(); fields.hasNext(); ) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    entry.set(field.getKey(), field.getValue().deepCopy());
                }
                entry.set("outputFields", outputFields.deepCopy());
                entry.set("mappings", mappings);
                entry.set("budgets", sinkNode.get("config").deepCopy());
                identities.add(sink.get("tableIdentity").textValue());
            } else if ("FILE_SINK".equals(kind)) {
                String format = EtlArtifactFormat.fromName(sinkNode.get("config").get("format").textValue()).name();
                String storage = artifacts.storageIdentity();
                String targetKey = EtlFileOutputContract.targetKey(storage + "\n" + nodeId);
                ObjectNode entry = sinks.addObject();
                entry.put("nodeId", nodeId);
                entry.put("kind", "FILE_SINK");
                entry.put("targetKey", targetKey);
                entry.put("format", format);
                entry.put("storageIdentity", storage);
                entry.set("outputFields", outputFields.deepCopy());
                entry.set("mappings", mappings);
                entry.set("budgets", sinkNode.get("config").deepCopy());
                identities.add(targetKey);
            } else if (EtlRouteOutboundContract.isOutboundSink(kind)) {
                String targetKey = EtlRouteOutboundContract.targetKey(kind, sinkNode.get("config"));
                ObjectNode entry = sinks.addObject();
                entry.put("nodeId", nodeId);
                entry.put("kind", kind);
                entry.put("targetKey", targetKey);
                entry.set("config", sinkNode.get("config").deepCopy());
                entry.set("outputFields", outputFields.deepCopy());
                entry.set("mappings", mappings);
                identities.add(targetKey);
            } else {
                throw failure(422, "ETL_CHAIN_SCHEMA_INVALID");
            }
        }
        plan.set("steps", derived.get("steps"));
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2)
                .put("capabilityVersion", EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY);
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        ArrayNode refs = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            refs.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        ArrayNode targets = snapshot.putArray("targetKeys");
        for (String identity : identities) targets.add(identity);
        EtlDagPlanner.validateSnapshot(snapshot, resolver);
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }

    private ObjectNode compileDag(JsonNode definition, ObjectNode graph, EtlSubflowContract.Resolver resolver, EtlTargetPlans plans) {
        String cap = EtlDagPlanner.capability(graph);
        if (EtlDagPlanner.ROUTE_OUTBOUND_CAPABILITY.equals(cap)) {
            return compileRouteOutboundDag(definition, graph, resolver, plans);
        }
        if (EtlDagPlanner.MULTI_SINK_CAPABILITY.equals(cap)) {
            return compileMultiSinkDag(definition, graph, resolver, plans);
        }
        ObjectNode derived = EtlDagPlanner.compile(graph, resolver);
        Map<String, JsonNode> inputs = new TreeMap<>();
        JsonNode sinkNode = null;
        for (JsonNode node : graph.get("nodes")) {
            if ("FILE_SOURCE".equals(node.get("kind").textValue())) inputs.put(node.get("id").textValue(), node);
            if ("JDBC_SINK".equals(node.get("kind").textValue())) sinkNode = node;
        }
        Map<Long, String> references = new TreeMap<>();
        ObjectNode plan = JSON.createObjectNode();
        ArrayNode sources = plan.putArray("sources");
        for (JsonNode node : inputs.values()) sources.add(inspectFile(node));
        ObjectNode sink = inspectSink(sinkNode, references, plans, () -> (ArrayNode) derived.get("outputFields"));
        ArrayNode mappings = EtlChainPlanner.identityMappings(derived.get("outputFields"));
        ObjectNode output = JSON.createObjectNode();
        output.set("fields", derived.get("outputFields").deepCopy());
        validateRecordMappings(output, sink, mappings);
        plan.set("sink", sink);
        plan.set("steps", derived.get("steps"));
        plan.set("outputFields", derived.get("outputFields"));
        plan.set("mappings", mappings);
        plan.set("budgets", sinkNode.get("config").deepCopy());
        ObjectNode snapshot = JSON.createObjectNode().put("protocolVersion", 2).put("capabilityVersion", EtlDagPlanner.capability(graph));
        snapshot.set("definition", definition.deepCopy());
        snapshot.set("plan", plan);
        // Contract section 3.1: only a v5 snapshot carries the inlined graph and the frozen references.
        if (EtlDagPlanner.SUBFLOW_CAPABILITY.equals(snapshot.get("capabilityVersion").textValue())) {
            snapshot.set("expandedDefinition", derived.get("expandedDefinition"));
            snapshot.set("subflowRefs", derived.get("subflowRefs"));
        }
        ArrayNode refs = snapshot.putArray("connections");
        for (Map.Entry<Long, String> ref : references.entrySet()) {
            refs.addObject().put("id", ref.getKey()).put("configurationHash", ref.getValue())
                    .put("credentialRef", "datasource:" + ref.getKey());
        }
        snapshot.putArray("targetKeys").add(sink.get("tableIdentity").textValue());
        EtlDagPlanner.validateSnapshot(snapshot, resolver);
        gate.assertReady();
        return (ObjectNode) EtlGraphContract.canonical(snapshot);
    }

    public static String configurationHash(DataSource source) {
        ObjectNode identity = JSON.createObjectNode();
        identity.put("id", source.getId());
        identity.put("dbType", source.getDbType());
        identity.put("host", source.getHost());
        identity.put("port", source.getPort());
        identity.put("dbName", source.getDbName());
        identity.put("username", source.getUsername());
        identity.put("charset", source.getCharset());
        identity.put("credentialDigest", hash(source.getPassword() == null ? "" : source.getPassword()));
        identity.put("updateTime", source.getUpdateTime() == null ? null : source.getUpdateTime().toString());
        return hash(EtlGraphContract.canonical(identity).toString());
    }

    public static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte item : digest) hex.append(String.format(Locale.ROOT, "%02x", item & 255));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    public static String quoted(String dialect, String identifier) {
        String quote = "MYSQL".equals(dialect) ? "`" : "\"";
        return quote + identifier.replace(quote, quote + quote) + quote;
    }

    ObjectNode inspectHttp(JsonNode node) {
        JsonNode config = node.get("config");
        ArrayNode fields = EtlFileSchema.validateHttpConfig(config);
        Map<String, Object> binding = httpPolicy.freeze(config.get("url").textValue());
        if (config.has("oauthTokenUrl")) {
            httpPolicy.freeze(config.get("oauthTokenUrl").textValue());
        }
        ObjectNode frozen = JSON.createObjectNode().put("nodeId", node.get("id").textValue())
                .put("url", (String) binding.get("url")).put("origin", (String) binding.get("origin"))
                .put("policyId", (String) binding.get("policyId")).put("policyHash", (String) binding.get("policyHash"))
                .put("format", config.get("format").textValue()).put("maxBytes", config.get("maxBytes").longValue())
                .put("maxPages", EtlFileSchema.httpMaxPages(config));
        frozen.set("fields", fields.deepCopy());
        if (config.has("retry")) frozen.set("retry", config.get("retry").deepCopy());
        for (String extra : new String[]{"secretRef", "authType", "authHeader"}) {
            if (config.has(extra)) frozen.set(extra, config.get(extra).deepCopy());
        }
        for (String extra : EtlFileSchema.HTTP_V2_OPTIONAL_FIELDS) {
            if (config.has(extra)) frozen.set(extra, config.get(extra).deepCopy());
        }
        return frozen;
    }

    ObjectNode inspectFile(JsonNode node) {
        JsonNode config = node.get("config");
        ArrayNode fields = EtlFileSchema.validateConfig(config);
        String assetId = config.get("assetId").textValue();
        JsonNode asset = JSON.valueToTree(files.inspect(assetId));
        EtlGraphContract.fields(asset, "assetId", "sizeBytes", "sha256", "storageIdentity");
        long size = EtlGraphContract.integer(asset, "sizeBytes", 1, 67108864);
        String digest = EtlGraphContract.text(asset, "sha256", 64, false);
        String storage = EtlGraphContract.text(asset, "storageIdentity", 64, false);
        if (!assetId.equals(EtlGraphContract.text(asset, "assetId", 36, false))
                || !digest.matches("[0-9a-f]{64}") || !storage.matches("[0-9a-f]{64}")) {
            throw failure(422, "ETL_FILE_BINDING_INVALID");
        }
        ObjectNode frozen = JSON.createObjectNode().put("nodeId", node.get("id").textValue())
                .put("assetId", assetId).put("sizeBytes", size).put("sha256", digest)
                .put("storageIdentity", storage).put("format", config.get("format").textValue());
        frozen.set("fields", fields.deepCopy());
        return frozen;
    }

    static void validateRecordMappings(ObjectNode source, ObjectNode sink, ArrayNode mappings) {
        validateRecordMappings(source, sink, mappings, null);
    }

    static void validateRecordMappings(ObjectNode source, ObjectNode sink, ArrayNode mappings, String acceptedNonNullField) {
        Map<String, JsonNode> sourceFields = new LinkedHashMap<>();
        for (JsonNode field : source.withArray("fields")) sourceFields.put(field.get("name").textValue(), field);
        Map<String, JsonNode> sinkColumns = columns(sink);
        Set<String> targets = new HashSet<>();
        for (JsonNode mapping : mappings) {
            String from = mapping.get("source").textValue();
            String to = mapping.get("target").textValue();
            JsonNode src = sourceFields.get(from);
            JsonNode dst = sinkColumns.get(to);
            if (src == null || dst == null) throw failure(422, "ETL_MAPPING_COLUMN_NOT_FOUND");
            if (dst.get("generated").booleanValue()) throw failure(422, "ETL_GENERATED_COLUMN_UNSUPPORTED");
            String type = src.get("type").textValue();
            if (!type.equals(dst.get("type").textValue()) || dst.get("unsigned").booleanValue()) {
                throw failure(422, "ETL_MAPPING_TYPE_MISMATCH");
            }
            if (src.get("nullable").booleanValue() && !dst.get("nullable").booleanValue()
                    && !(from.equals(acceptedNonNullField) && from.equals(to))) {
                throw failure(422, "ETL_MAPPING_NULLABILITY_MISMATCH");
            }
            int precision = dst.get("precision").intValue();
            int scale = dst.get("scale").intValue();
            int sqlType = dst.get("sqlType").intValue();
            if ("DECIMAL".equals(type)) {
                int sourcePrecision = src.get("precision").intValue();
                int sourceScale = src.get("scale").intValue();
                if (precision < 1 || precision > 1000 || scale < sourceScale || scale > precision
                        || precision - scale < sourcePrecision - sourceScale) {
                    throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
                }
            } else if ("INT64".equals(type) && sqlType != Types.BIGINT) {
                throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
            } else if (("STRING".equals(type) || "BINARY".equals(type))
                    && (precision < 1 || src.get("maxLength").intValue() > precision)) {
                throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
            } else if ("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)) {
                int digits = fractionalSecondPrecision(dst, sink.get("dialect").textValue());
                String name = dst.get("typeName").asText().toLowerCase(Locale.ROOT);
                if (digits < src.get("fractionalSecondPrecision").intValue()
                        || ("TIME".equals(type) && (sqlType != Types.TIME || name.equals("timetz") || name.equals("time with time zone")))
                        || ("LOCAL_DATETIME".equals(type) && (sqlType != Types.TIMESTAMP
                        || name.equals("timestamptz") || name.equals("timestamp with time zone")))) {
                    throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
                }
            } else if (("BOOLEAN".equals(type) && precision != 1)
                    || ("DATE".equals(type) && "MYSQL".equals(sink.get("dialect").textValue())
                    && "year".equalsIgnoreCase(dst.get("typeName").asText()))) {
                throw failure(422, "ETL_MAPPING_TYPE_MISMATCH");
            }
            targets.add(to);
        }
        for (JsonNode key : sink.withArray("primaryKeys")) {
            if (!targets.contains(key.textValue())) throw failure(422, "ETL_PRIMARY_KEY_MAPPING_REQUIRED");
        }
        for (Map.Entry<String, JsonNode> entry : sinkColumns.entrySet()) {
            JsonNode column = entry.getValue();
            if (!targets.contains(entry.getKey()) && !column.get("nullable").booleanValue()
                    && !column.get("defaultPresent").booleanValue() && !column.get("autoIncrement").booleanValue()
                    && !column.get("generated").booleanValue()) throw failure(422, "ETL_REQUIRED_TARGET_COLUMN");
        }
    }

    private ObjectNode inspectSink(JsonNode node, Map<Long, String> references, EtlTargetPlans plans,
                                   java.util.function.Supplier<ArrayNode> output) {
        if (!node.at("/config/tableCreation").isMissingNode()) {
            return inspect(node, true, references, plans, output);
        }
        return inspect(node, true, references);
    }

    ObjectNode inspect(JsonNode node, boolean target, Map<Long, String> references) {
        return inspect(node, target, references, null, null);
    }

    private ObjectNode inspect(JsonNode node, boolean target, Map<Long, String> references, EtlTargetPlans plans,
                               java.util.function.Supplier<ArrayNode> output) {
        JsonNode config = node.path("config");
        boolean byId = config.has("dataSourceId");
        boolean byRef = config.has("dataSourceRef");
        if (byId && byRef) throw failure(409, "ETL_ENVIRONMENT_BINDING_AMBIGUOUS");
        if (!byId && !byRef) throw failure(422, "ETL_ENVIRONMENT_BINDING_MISSING");
        DataSource dataSource;
        if (byRef) {
            try {
                dataSource = EtlEnvironmentBinding.resolve(dataSources, config.path("dataSourceRef").asText());
            } catch (EtlFlowException binding) {
                throw failure(binding.getStatus(), binding.getCode());
            }
        } else {
            long requestedId = config.path("dataSourceId").longValue();
            dataSource = dataSources.selectById(requestedId);
            if (dataSource == null || Integer.valueOf(1).equals(dataSource.getDeleted())) {
                throw failure(404, "ETL_CONNECTION_NOT_FOUND");
            }
        }
        if (dataSource.getId() == null) throw failure(422, "ETL_ENVIRONMENT_BINDING_MISSING");
        long id = dataSource.getId();
        String dialect = dataSource.getDbType() == null ? "" : dataSource.getDbType().toUpperCase(Locale.ROOT);
        if (!EtlP5TransformContract.isSupportedJdbcDialect(dialect)) {
            throw failure(422, "ETL_CONNECTOR_UNAVAILABLE");
        }
        String configHash = configurationHash(dataSource);
        if (credentialResolver != null) {
            try {
                credentialResolver.assertLegacySnapshotCredentialUnchanged(dataSource);
            } catch (RuntimeException unproven) {
                throw failure(409, "ETL_CONNECTION_CHANGED");
            }
        }
        String previous = references.put(id, configHash);
        if (previous != null && !previous.equals(configHash)) throw failure(409, "ETL_CONNECTION_CHANGED");
        try (Connection connection = connections.getConnection(dataSource)) {
            connection.setNetworkTimeout(Runnable::run, 10000);
            DatabaseMetaData metadata = connection.getMetaData();
            boolean mysql = "MYSQL".equals(dialect);
            boolean postgres = "POSTGRESQL".equals(dialect);
            if ((mysql || postgres) && (!metadata.supportsTransactions() || metadata.getDatabaseMajorVersion() != (mysql ? 8 : 16)
                    || !(mysql ? "MySQL" : "PostgreSQL").equalsIgnoreCase(metadata.getDatabaseProductName()))) {
                throw failure(422, "ETL_SERVER_CAPABILITY_UNAVAILABLE");
            }
            if (mysql) {
                try (Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(10);
                    statement.execute("SET SESSION time_zone = '+00:00'");
                }
            }
            String catalog = connection.getCatalog();
            String namespace = config.path("schema").textValue();
            if (namespace.isEmpty()) namespace = mysql ? catalog : connection.getSchema();
            if (catalog == null || catalog.isEmpty() || namespace == null || namespace.isEmpty()) {
                throw failure(422, "ETL_NAMESPACE_REQUIRED");
            }
            String table = config.path("table").textValue();
            boolean missing = plans != null && EtlTargetPlans.missing(connection, dialect, namespace, table);
            if (!missing) assertTable(metadata, mysql ? namespace : catalog, mysql ? null : namespace, table);
            ServerIdentity identity = serverIdentity(connection, dialect, namespace, table, target, missing);
            ObjectNode frozen = JSON.createObjectNode().put("nodeId", node.path("id").asText())
                    .put("connectionId", id).put("configurationHash", configHash).put("dialect", dialect)
                    .put("catalog", mysql ? namespace : catalog).put("schema", mysql ? "" : namespace)
                    .put("table", table).put("tableIdentity", identity.tableIdentity)
                    .put("serverIdentity", identity.serverIdentity)
                    .put("driverName", metadata.getDriverName()).put("driverVersion", metadata.getDriverVersion())
                    .put("serverMajorVersion", metadata.getDatabaseMajorVersion());
            if (missing) {
                plans.planMissing(node, frozen, output.get());
                gate.assertReady();
                return frozen;
            }
            ArrayNode columns = frozen.putArray("columns");
            String escape = metadata.getSearchStringEscape();
            try (ResultSet rows = metadata.getColumns(mysql ? namespace : catalog,
                    mysql ? null : pattern(namespace, escape), pattern(table, escape), "%")) {
                Set<String> names = new HashSet<>();
                while (rows.next()) {
                    if (!table.equals(rows.getString("TABLE_NAME"))) continue;
                    if (columns.size() >= 512) throw failure(422, "ETL_COLUMN_LIMIT");
                    String name = rows.getString("COLUMN_NAME");
                    if (name == null || !names.add(name)) throw failure(422, "ETL_INVALID_SCHEMA");
                    int nullable = rows.getInt("NULLABLE");
                    if (nullable != DatabaseMetaData.columnNoNulls && nullable != DatabaseMetaData.columnNullable) {
                        throw failure(422, "ETL_NULLABILITY_UNKNOWN");
                    }
                    int sqlType = rows.getInt("DATA_TYPE");
                    String typeName = rows.getString("TYPE_NAME");
                    int precision = rows.getInt("COLUMN_SIZE");
                    int scale = rows.getInt("DECIMAL_DIGITS");
                    boolean unsigned = typeName != null && typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED");
                    ObjectNode column = columns.addObject().put("name", name).put("sqlType", sqlType)
                            .put("typeName", typeName).put("precision", precision).put("scale", scale)
                            .put("nullable", nullable == DatabaseMetaData.columnNullable)
                            .put("autoIncrement", "YES".equals(rows.getString("IS_AUTOINCREMENT")))
                            .put("generated", "YES".equals(rows.getString("IS_GENERATEDCOLUMN")))
                            .put("defaultPresent", rows.getString("COLUMN_DEF") != null).put("unsigned", unsigned);
                    column.put("type", logicalType(dialect, sqlType, typeName, precision));
                }
            }
            if (columns.size() == 0) throw failure(422, "ETL_TABLE_NOT_FOUND");
            TreeMap<Integer, String> keys = new TreeMap<>();
            try (ResultSet rows = metadata.getPrimaryKeys(mysql ? namespace : catalog, mysql ? null : namespace, table)) {
                while (rows.next()) {
                    int sequence = rows.getInt("KEY_SEQ");
                    String name = rows.getString("COLUMN_NAME");
                    if (sequence < 1 || keys.size() >= 16 || keys.put(sequence, name) != null) {
                        throw failure(422, "ETL_INVALID_PRIMARY_KEY");
                    }
                }
            }
            if (keys.isEmpty()) throw failure(422, "ETL_PRIMARY_KEY_REQUIRED");
            ArrayNode primaryKeys = frozen.putArray("primaryKeys");
            for (Map.Entry<Integer, String> key : keys.entrySet()) {
                if (key.getKey() != primaryKeys.size() + 1) throw failure(422, "ETL_INVALID_PRIMARY_KEY");
                primaryKeys.add(key.getValue());
            }
            if (plans != null) {
                EtlTargetDdl.validateNames(dialect, namespace, table, output.get());
                plans.existing(node, frozen);
            }
            gate.assertReady();
            return frozen;
        } catch (EtlFlowException | EtlGraphContract.ContractException ex) {
            throw ex;
        } catch (CompilationException ex) {
            throw ex;
        } catch (Exception ex) {
            gate.assertReady();
            throw failure(422, "ETL_JDBC_PREFLIGHT_FAILED");
        }
    }


    /** Query sources freeze the prepared SQL and its result metadata without executing the query. */
    private ObjectNode inspectQuery(JsonNode node, JsonNode definition, Map<Long, String> references) {
        JsonNode config = node.path("config");
        boolean byId = config.has("dataSourceId");
        boolean byRef = config.has("dataSourceRef");
        if (byId == byRef) throw failure(409, "ETL_ENVIRONMENT_BINDING_AMBIGUOUS");
        DataSource dataSource;
        if (byRef) {
            try { dataSource = EtlEnvironmentBinding.resolve(dataSources, config.path("dataSourceRef").asText()); }
            catch (EtlFlowException binding) { throw failure(binding.getStatus(), binding.getCode()); }
        } else {
            long requestedId = config.path("dataSourceId").longValue();
            dataSource = dataSources.selectById(requestedId);
            if (dataSource == null || Integer.valueOf(1).equals(dataSource.getDeleted())) {
                throw failure(404, "ETL_CONNECTION_NOT_FOUND");
            }
        }
        if (dataSource.getId() == null) throw failure(422, "ETL_ENVIRONMENT_BINDING_MISSING");
        long id = dataSource.getId();
        String dialect = dataSource.getDbType() == null ? "" : dataSource.getDbType().toUpperCase(Locale.ROOT);
        if (!("MYSQL".equals(dialect) || "POSTGRESQL".equals(dialect))) {
            throw failure(422, "ETL_CONNECTOR_UNAVAILABLE");
        }
        String configHash = configurationHash(dataSource);
        if (credentialResolver != null) {
            try { credentialResolver.assertLegacySnapshotCredentialUnchanged(dataSource); }
            catch (RuntimeException unproven) { throw failure(409, "ETL_CONNECTION_CHANGED"); }
        }
        String previous = references.put(id, configHash);
        if (previous != null && !previous.equals(configHash)) throw failure(409, "ETL_CONNECTION_CHANGED");

        QuerySqlContract.Validated query;
        try { query = QuerySqlContract.validate(config.path("querySql").asText(null)); }
        catch (RuntimeException rejected) { throw failure(422, "ETL_QUERY_SQL_REJECTED"); }
        ArrayNode parameterSchema = JSON.createArrayNode();
        JsonNode declared = definition.get("parameters");
        Set<String> declaredNames = new HashSet<>();
        if (declared != null) {
            if (!declared.isArray() || declared.size() > 64) throw failure(422, "ETL_PARAMETER_SCHEMA");
            for (JsonNode parameter : declared) {
                String name = EtlGraphContract.identifier(parameter, "name", false);
                if (!declaredNames.add(name)) throw failure(422, "ETL_PARAMETER_DUPLICATE");
                parameterSchema.add(parameter.deepCopy());
            }
        }
        if (!declaredNames.equals(query.parameterNames)) throw failure(422, "ETL_PARAMETER_SCHEMA");

        try (Connection connection = connections.getConnection(dataSource)) {
            connection.setNetworkTimeout(Runnable::run, 10000);
            DatabaseMetaData database = connection.getMetaData();
            boolean mysql = "MYSQL".equals(dialect);
            int requiredMajor = mysql ? 8 : 16;
            String product = mysql ? "MySQL" : "PostgreSQL";
            if (database == null || !database.supportsTransactions() || database.getDatabaseMajorVersion() != requiredMajor
                    || !product.equalsIgnoreCase(database.getDatabaseProductName())) {
                throw failure(422, "ETL_SERVER_CAPABILITY_UNAVAILABLE");
            }
            if (mysql) {
                try (Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(10);
                    statement.execute("SET SESSION time_zone = '+00:00'");
                }
            }
            String catalog = connection.getCatalog();
            String namespace = mysql ? catalog : connection.getSchema();
            if (catalog == null || catalog.isEmpty() || namespace == null || namespace.isEmpty()) {
                throw failure(422, "ETL_NAMESPACE_REQUIRED");
            }
            if (!connection.getAutoCommit()) throw failure(422, "ETL_QUERY_PREFLIGHT_FAILED");
            connection.setReadOnly(true);
            if (!connection.isReadOnly()) throw failure(422, "ETL_QUERY_PREFLIGHT_FAILED");
            ServerIdentity identity = serverIdentity(connection, dialect, namespace, "query-source", false);
            ArrayNode columns = JSON.createArrayNode();
            try (PreparedStatement statement = connection.prepareStatement(query.jdbcSql)) {
                statement.setQueryTimeout(10);
                ResultSetMetaData result = statement.getMetaData();
                if (result == null) throw failure(422, "ETL_QUERY_METADATA_UNAVAILABLE");
                int count = result.getColumnCount();
                if (count < 1 || count > 256) throw failure(422, "ETL_COLUMN_LIMIT");
                Set<String> labels = new HashSet<>();
                for (int i = 1; i <= count; i++) {
                    String label = result.getColumnLabel(i);
                    String typeName = result.getColumnTypeName(i);
                    int nullable = result.isNullable(i);
                    int sqlType = result.getColumnType(i);
                    int precision = result.getPrecision(i);
                    int scale = result.getScale(i);
                    if (label == null || label.trim().isEmpty() || !labels.add(label.toLowerCase(Locale.ROOT))
                            || typeName == null || typeName.trim().isEmpty()
                            || (nullable != ResultSetMetaData.columnNoNulls && nullable != ResultSetMetaData.columnNullable)
                            || precision < 0 || scale < 0) throw failure(422, "ETL_QUERY_METADATA_INVALID");
                    boolean numeric = sqlType == Types.TINYINT || sqlType == Types.SMALLINT || sqlType == Types.INTEGER
                            || sqlType == Types.BIGINT || sqlType == Types.DECIMAL || sqlType == Types.NUMERIC;
                    boolean unsigned = typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED")
                            || (numeric && !result.isSigned(i));
                    ObjectNode column = columns.addObject().put("name", label).put("sqlType", sqlType)
                            .put("typeName", typeName).put("precision", precision).put("scale", scale)
                            .put("nullable", nullable == ResultSetMetaData.columnNullable)
                            .put("autoIncrement", false).put("generated", false).put("defaultPresent", false)
                            .put("unsigned", unsigned);
                    column.put("type", logicalType(dialect, sqlType, typeName, precision));
                }
            }
            ObjectNode frozen = JSON.createObjectNode().put("nodeId", node.path("id").asText())
                    .put("connectionId", id).put("configurationHash", configHash).put("dialect", dialect)
                    .put("catalog", catalog).put("schema", mysql ? "" : namespace)
                    .put("sourceMode", "QUERY").put("querySql", query.normalizedSql)
                    .put("queryHash", hash(query.normalizedSql))
                    .put("parameterSchemaHash", hash(EtlGraphContract.canonical(parameterSchema).toString()))
                    .put("outputSchemaHash", hash(EtlGraphContract.canonical(columns).toString()))
                    .put("serverIdentity", identity.serverIdentity)
                    .put("driverName", database.getDriverName()).put("driverVersion", database.getDriverVersion())
                    .put("serverMajorVersion", database.getDatabaseMajorVersion());
            frozen.set("parameterSchema", parameterSchema);
            ArrayNode order = frozen.putArray("parameterOrder");
            for (String name : query.parameterOrder) order.add(name);
            frozen.set("columns", columns);
            gate.assertReady();
            return frozen;
        } catch (CompilationException ex) {
            throw ex;
        } catch (Exception ex) {
            gate.assertReady();
            throw failure(422, "ETL_QUERY_PREFLIGHT_FAILED");
        }
    }

    static ObjectNode queryBudget(JsonNode sinkConfig) {
        ObjectNode budget = JSON.createObjectNode();
        budget.put("maxRows", sinkConfig.has("maxRows") ? EtlGraphContract.integer(sinkConfig, "maxRows", 1, 100_000) : 10_000);
        budget.put("timeoutSeconds", sinkConfig.has("timeoutSeconds")
                ? EtlGraphContract.integer(sinkConfig, "timeoutSeconds", 1, 600) : 300);
        budget.put("maxValueBytes", sinkConfig.has("maxValueBytes")
                ? EtlGraphContract.integer(sinkConfig, "maxValueBytes", 1024, 1_048_576) : 65_536);
        budget.put("maxTotalBytes", 8L * 1024 * 1024);
        return budget;
    }

    private static void assertTable(DatabaseMetaData metadata, String catalog, String schema, String table) throws Exception {
        String escape = metadata.getSearchStringEscape();
        int found = 0;
        int scanned = 0;
        try (ResultSet rows = metadata.getTables(catalog, schema == null ? null : pattern(schema, escape),
                pattern(table, escape), new String[]{"TABLE"})) {
            while (rows.next()) {
                if (++scanned > 64) throw failure(422, "ETL_METADATA_LIMIT");
                String rowCatalog = rows.getString("TABLE_CAT");
                // pgjdbc 的行级 catalog 可为空；实际连接和元数据查询仍绑定数据库。
                if (table.equals(rows.getString("TABLE_NAME"))
                        && (catalog.equals(rowCatalog) || (schema != null && rowCatalog == null))
                        && (schema == null || schema.equals(rows.getString("TABLE_SCHEM")))) found++;
            }
        }
        if (found != 1) throw failure(422, "ETL_TABLE_NOT_FOUND");
    }

    public static boolean matchesTargetIdentity(Connection connection, String dialect, String namespace,
                                                String table, String expectedServerIdentity,
                                                String expectedTableIdentity) throws Exception {
        if (expectedServerIdentity == null || !expectedServerIdentity.matches("[0-9a-f]{64}")
                || expectedTableIdentity == null || !expectedTableIdentity.matches("[0-9a-f]{64}")) return false;
        ServerIdentity actual = serverIdentity(connection, dialect, namespace, table, true);
        return expectedServerIdentity.equals(actual.serverIdentity)
                && expectedTableIdentity.equals(actual.tableIdentity);
    }

    static ServerIdentity serverIdentity(Connection connection, boolean mysql, String namespace,
                                                  String table, boolean target) throws Exception {
        return serverIdentity(connection, mysql ? "MYSQL" : "POSTGRESQL", namespace, table, target);
    }

    static ServerIdentity serverIdentity(Connection connection, String dialect, String namespace,
                                                  String table, boolean target) throws Exception {
        return serverIdentity(connection, dialect, namespace, table, target, false);
    }

    private static ServerIdentity serverIdentity(Connection connection, String dialect, String namespace,
                                                 String table, boolean target, boolean missing) throws Exception {
        String normalizedDialect = dialect == null ? "POSTGRESQL" : dialect.toUpperCase(Locale.ROOT);
        boolean mysql = "MYSQL".equals(normalizedDialect);
        boolean postgres = "POSTGRESQL".equals(normalizedDialect);
        String id;
        String canonicalNamespace = namespace;
        String canonicalTable = table;
        if (mysql) {
            try (Statement query = connection.createStatement()) {
                query.setQueryTimeout(10);
                try (ResultSet row = query.executeQuery("SELECT @@server_uuid, @@lower_case_table_names, @@SESSION.sql_mode")) {
                    if (!row.next()) throw failure(422, "ETL_SERVER_IDENTITY_UNAVAILABLE");
                    id = row.getString(1);
                    int casing = row.getInt(2);
                    if (casing < 0 || casing > 2) throw failure(422, "ETL_SERVER_IDENTITY_UNAVAILABLE");
                    if (casing != 0) {
                        canonicalNamespace = namespace.toLowerCase(Locale.ROOT);
                        canonicalTable = table.toLowerCase(Locale.ROOT);
                    }
                    String mode = "," + row.getString(3) + ",";
                    if (target && !mode.contains(",STRICT_TRANS_TABLES,") && !mode.contains(",STRICT_ALL_TABLES,")) {
                        throw failure(422, "ETL_STRICT_SQL_MODE_REQUIRED");
                    }
                }
            }
            if (target && !missing) {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")) {
                    query.setQueryTimeout(10);
                    query.setString(1, namespace);
                    query.setString(2, table);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !"InnoDB".equalsIgnoreCase(row.getString(1)) || row.next()) {
                            throw failure(422, "ETL_TRANSACTIONAL_TABLE_REQUIRED");
                        }
                    }
                }
            }
        } else if (postgres) {
            try (Statement query = connection.createStatement()) {
                query.setQueryTimeout(10);
                try (ResultSet row = query.executeQuery("SELECT system_identifier::text FROM pg_control_system()")) {
                    if (!row.next()) throw failure(422, "ETL_SERVER_IDENTITY_UNAVAILABLE");
                    id = row.getString(1);
                }
            }
            canonicalNamespace = connection.getCatalog() + "\u0000" + namespace;
        } else {
            DatabaseMetaData md = connection.getMetaData();
            String url = md == null ? "" : String.valueOf(md.getURL());
            String product = md == null ? normalizedDialect : String.valueOf(md.getDatabaseProductName());
            id = hash(normalizedDialect + "\u0000" + product + "\u0000" + url);
            String catalogName = connection.getCatalog();
            canonicalNamespace = (catalogName == null ? "" : catalogName) + "\u0000" + namespace;
        }
        if (id == null || id.isEmpty() || id.length() > 128 || !id.matches("[A-Za-z0-9_-]+")) {
            throw failure(422, "ETL_SERVER_IDENTITY_UNAVAILABLE");
        }
        String server = hash(normalizedDialect + "\u0000" + id);
        return new ServerIdentity(server, hash("jdbc-target-v1\u0000" + server + "\u0000"
                + canonicalNamespace + "\u0000" + canonicalTable));
    }

    void validatePredicate(ObjectNode source, JsonNode config, ArrayNode mappings) {
        validatePredicate(source, config, mappings, false);
    }

    void validatePredicate(ObjectNode source, JsonNode config, ArrayNode mappings, boolean allowWatermark) {
        String predicate = config.has("whereCondition") ? config.path("whereCondition").textValue().trim() : "";
        source.put("whereCondition", predicate);
        if (config.has("querySql") || !"TABLE".equals(config.path("sourceMode").asText("TABLE"))) {
            throw failure(422, "ETL_QUERY_TOPOLOGY_UNSUPPORTED");
        }
        if (allowWatermark) applyWatermark(source, config);
        else if (config.has("watermarkMode") || config.has("watermarkColumns")) {
            throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
        }
        String dialect = source.path("dialect").asText();
        Set<String> names = new java.util.LinkedHashSet<>();
        for (JsonNode mapping : mappings) names.add(mapping.path("source").asText());
        StringBuilder sql = new StringBuilder("SELECT ");
        for (String name : names) {
            if (sql.length() > 7) sql.append(',');
            sql.append(quoted(dialect, name));
        }
        String namespace = source.path("schema").asText();
        if (namespace.isEmpty()) namespace = source.path("catalog").asText();
        sql.append(" FROM ").append(quoted(dialect, namespace)).append('.')
                .append(quoted(dialect, source.path("table").asText())).append(" WHERE ");
        if (!predicate.isEmpty()) sql.append('(').append(predicate).append(") AND ");
        sql.append("1=0");
        DataSource dataSource = dataSources.selectById(source.path("connectionId").longValue());
        if (dataSource == null || !configurationHash(dataSource).equals(source.path("configurationHash").asText())) {
            throw failure(409, "ETL_CONNECTION_CHANGED");
        }
        try (Connection connection = connections.getConnection(dataSource);
             PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setQueryTimeout(10);
            try (ResultSet ignored = statement.executeQuery()) {
                gate.assertReady();
            }
        } catch (Exception ex) {
            gate.assertReady();
            throw failure(422, "ETL_SOURCE_QUERY_REJECTED");
        }
    }


    /** A Java String comparison cannot reproduce the ordering or equality of a database collation.
     * Require a witness for the entire new tuple using the same column-side > as the Worker. No
     * source values leave the database. An unavailable source cannot confirm a checkpoint. */
    boolean increasingCursor(JsonNode source, JsonNode previous, JsonNode next) {
        String dialect = source.path("dialect").asText();
        boolean mysql = "MYSQL".equals(dialect);
        JsonNode names = source.path("watermarkColumns"), tags = next.path("typeTags");
        int count = names.size();
        if ((!mysql && !"POSTGRESQL".equals(dialect)) || !names.isArray() || count < 1 || count > 8
                || !names.equals(previous.path("cols")) || !names.equals(next.path("cols"))
                || !tags.isArray() || tags.size() != count || !tags.equals(previous.path("typeTags"))
                || !previous.path("values").isArray() || previous.path("values").size() != count
                || !next.path("values").isArray() || next.path("values").size() != count) return false;
        String namespace = source.path(mysql ? "catalog" : "schema").asText();
        String table = source.path("table").asText();
        List<String> keys = new ArrayList<>();
        List<String> predicates = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String key = names.get(i).textValue();
            boolean verified = false;
            for (JsonNode column : source.path("columns")) {
                if (key != null && key.equals(column.path("name").textValue()) && tags.get(i).equals(column.get("type"))) {
                    verified = true;
                    break;
                }
            }
            if (!verified) return false;
            keys.add(quoted(dialect, key));
            predicates.add(keys.get(i) + " = ?");
        }
        String sql = "SELECT 1 FROM " + quoted(dialect, namespace) + "." + quoted(dialect, table)
                + " WHERE " + String.join(" AND ", predicates) + " AND (" + String.join(",", keys)
                + ") > (" + String.join(",", java.util.Collections.nCopies(count, "?")) + ") LIMIT 1";
        gate.assertReady();
        long id = source.path("connectionId").asLong();
        DataSource data = dataSources.selectById(id);
        if (data == null || Integer.valueOf(1).equals(data.getDeleted()) || !Long.valueOf(id).equals(data.getId())
                || !configurationHash(data).equals(source.path("configurationHash").textValue())) return false;
        if (credentialResolver != null) credentialResolver.assertLegacySnapshotCredentialUnchanged(data);
        try (Connection connection = connections.getConnection(data)) {
            connection.setNetworkTimeout(Runnable::run, 10000);
            connection.setReadOnly(true);
            if (!connection.isReadOnly()) return false;
            if (mysql) {
                try (Statement session = connection.createStatement()) {
                    session.setQueryTimeout(10);
                    session.execute("SET SESSION time_zone = '+00:00'");
                }
            }
            ServerIdentity identity = serverIdentity(connection, dialect, namespace, table, false);
            if (!identity.serverIdentity.equals(source.path("serverIdentity").textValue())
                    || !identity.tableIdentity.equals(source.path("tableIdentity").textValue())) return false;
            try (PreparedStatement query = connection.prepareStatement(sql)) {
                query.setQueryTimeout(10);
                for (int i = 0; i < count; i++) {
                    String tag = tags.get(i).textValue();
                    bindCursor(query, i + 1, tag, next.get("values").get(i), mysql);
                    bindCursor(query, count + i + 1, tag, previous.get("values").get(i), mysql);
                }
                gate.assertReady();
                try (ResultSet row = query.executeQuery()) { return row.next(); }
            }
        } catch (Exception unproven) {
            throw failure(503, "ETL_CHECKPOINT_UNAVAILABLE");
        }
    }

    private static void bindCursor(PreparedStatement query, int index, String tag, JsonNode value, boolean mysql)
            throws java.sql.SQLException {
        if (value.isNumber()) {
            if ("INT64".equals(tag)) { query.setLong(index, value.decimalValue().longValueExact()); return; }
            if ("DECIMAL".equals(tag)) { query.setBigDecimal(index, value.decimalValue()); return; }
        }
        if ("BOOLEAN".equals(tag) && value.isBoolean()) { query.setBoolean(index, value.booleanValue()); return; }
        if (!value.isTextual()) throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
        String text = value.textValue();
        switch (tag) {
            case "STRING": query.setString(index, text); break;
            case "BINARY": query.setBytes(index, java.util.Base64.getDecoder().decode(text)); break;
            case "DATE": query.setObject(index, java.time.LocalDate.parse(text), Types.DATE); break;
            case "TIME": query.setObject(index, java.time.LocalTime.parse(text), Types.TIME); break;
            case "LOCAL_DATETIME": query.setObject(index, java.time.LocalDateTime.parse(text), Types.TIMESTAMP); break;
            case "INSTANT":
                java.time.Instant instant = java.time.Instant.parse(text);
                if (mysql) query.setTimestamp(index, java.sql.Timestamp.from(instant),
                        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")));
                else query.setObject(index, instant.atOffset(java.time.ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
                break;
            default: throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
        }
    }

    /** EXP-13A: an append-only cursor must be declared on a subset of the source primary key. */
    static void applyWatermark(ObjectNode source, JsonNode config) {
        boolean hasMode = config.has("watermarkMode");
        boolean hasColumns = config.has("watermarkColumns");
        if (!hasMode && !hasColumns) { return; }
        if (!hasMode || !hasColumns || !"APPEND_ONLY".equals(config.path("watermarkMode").asText())) {
            throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
        }
        JsonNode requested = config.path("watermarkColumns");
        if (!requested.isArray() || requested.size() < 1 || requested.size() > 8) {
            throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
        }
        java.util.Set<String> primaryKeys = new java.util.HashSet<>();
        for (JsonNode key : source.path("primaryKeys")) { primaryKeys.add(key.asText()); }
        java.util.Set<String> unique = new java.util.LinkedHashSet<>();
        ArrayNode copy = JSON.createArrayNode();
        for (JsonNode column : requested) {
            if (!column.isTextual()) { throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED"); }
            String name = column.textValue();
            if (!unique.add(name) || !primaryKeys.contains(name)) {
                throw failure(422, "ETL_WATERMARK_KEY_UNSUPPORTED");
            }
            copy.add(name);
        }
        source.set("watermarkColumns", copy);
        source.put("watermarkMode", "APPEND_ONLY");
    }


    /**
     * EXP-13B: the target write mode is selectable only under the upsert capability. INSERT keeps
     * the existing PK-required mapping rule; DELETE_MARKED additionally requires a boolean source
     * flag and a same-order, same-name primary-key mapping so a target delete never guesses a key.
     */
    static String applyWriteMode(ObjectNode source, ObjectNode sink, ArrayNode mappings,
                                JsonNode sinkConfig, JsonNode sourceConfig) {
        return applyWriteMode(source, sink, mappings, sinkConfig, sourceConfig, JSON.createArrayNode());
    }

    static String applyWriteMode(ObjectNode source, ObjectNode sink, ArrayNode mappings,
                                 JsonNode sinkConfig, JsonNode sourceConfig, JsonNode steps) {
        String mode = sinkConfig.has("writeMode") ? sinkConfig.path("writeMode").asText() : "INSERT";
        boolean flagged = sourceConfig.has("deleteFlagColumn");
        if ("INSERT".equals(mode)) {
            if (flagged) throw failure(422, "ETL_WRITE_MODE_UNAVAILABLE");
            return null;
        }
        if (!"UPSERT".equals(mode) && !"DELETE_MARKED".equals(mode)) {
            throw failure(422, "ETL_WRITE_MODE_UNAVAILABLE");
        }
        if (!source.has("primaryKeys")) throw failure(422, "ETL_WRITE_MODE_UNAVAILABLE");
        if (!"DELETE_MARKED".equals(mode)) {
            if (flagged) throw failure(422, "ETL_WRITE_MODE_UNAVAILABLE");
            return null;
        }
        if (!flagged) throw failure(422, "ETL_UPSERT_KEY_UNSUPPORTED");
        String column = sourceConfig.path("deleteFlagColumn").asText();
        JsonNode flag = null;
        for (JsonNode candidate : source.withArray("columns")) {
            if (candidate.path("name").asText().equals(column)) flag = candidate;
        }
        if (column.isEmpty() || flag == null || !"BOOLEAN".equals(flag.path("type").asText())) {
            throw failure(422, "ETL_UPSERT_KEY_UNSUPPORTED");
        }
        JsonNode sourceKeys = source.path("primaryKeys");
        if (!sourceKeys.isArray() || sourceKeys.size() == 0 || !sourceKeys.equals(sink.get("primaryKeys"))) {
            throw failure(422, "ETL_UPSERT_KEY_UNSUPPORTED");
        }
        Set<String> seenKeys = new HashSet<>();
        for (JsonNode key : sourceKeys) {
            if (!key.isTextual() || !seenKeys.add(key.textValue()) || !identityKey(key.textValue(), mappings)
                    || !preservesDeleteKey(key.textValue(), steps)) {
                throw failure(422, "ETL_UPSERT_KEY_UNSUPPORTED");
            }
        }
        return column;
    }

    private static boolean identityKey(String key, JsonNode mappings) {
        for (JsonNode mapping : mappings) {
            if (key.equals(mapping.path("target").textValue())) return key.equals(mapping.path("source").textValue());
        }
        return false;
    }

    // Output mappings bind the final record to the sink. Only the ordered steps can prove that a
    // same-named key was never removed, replaced by another column or computed along the way.
    private static boolean preservesDeleteKey(String key, JsonNode steps) {
        for (JsonNode step : steps) {
            JsonNode config = step.get("config");
            switch (step.get("kind").textValue()) {
                case "FILTER":
                    break;
                case "MAP":
                    if (!identityKey(key, config.get("mappings"))) return false;
                    break;
                case "TYPE_CAST":
                case "NULL_POLICY":
                    for (JsonNode rule : config.get("fields")) {
                        if (key.equals(rule.get("name").textValue()) && !"FAIL".equals(rule.path("action").asText())) return false;
                    }
                    break;
                default:
                    return false;
            }
        }
        return true;
    }

    private static void validateMappings(ObjectNode source, ObjectNode sink, ArrayNode mappings) {
        Map<String, JsonNode> sourceColumns = columns(source);
        Map<String, JsonNode> sinkColumns = columns(sink);
        Map<String, String> targets = new LinkedHashMap<>();
        for (JsonNode mapping : mappings) {
            String from = mapping.path("source").asText();
            String to = mapping.path("target").asText();
            JsonNode src = sourceColumns.get(from);
            JsonNode dst = sinkColumns.get(to);
            if (src == null || dst == null) throw failure(422, "ETL_MAPPING_COLUMN_NOT_FOUND");
            if (dst.path("generated").asBoolean()) throw failure(422, "ETL_GENERATED_COLUMN_UNSUPPORTED");
            String type = src.path("type").asText();
            if ("UNSUPPORTED".equals(type) || !type.equals(dst.path("type").asText())) {
                throw failure(422, "ETL_MAPPING_TYPE_MISMATCH");
            }
            if (src.path("nullable").asBoolean() && !dst.path("nullable").asBoolean()) {
                throw failure(422, "ETL_MAPPING_NULLABILITY_MISMATCH");
            }
            if ("DECIMAL".equals(type)) {
                int precision = src.path("precision").asInt();
                int scale = src.path("scale").asInt();
                if (precision < 1 || precision > 1000 || scale < 0 || scale > precision
                        || dst.path("precision").asInt() < 1 || dst.path("precision").asInt() > 1000
                        || dst.path("scale").asInt() < scale
                        || dst.path("precision").asInt() - dst.path("scale").asInt() < precision - scale
                        || (!src.path("unsigned").asBoolean() && dst.path("unsigned").asBoolean())) {
                    throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
                }
            } else if ("INT64".equals(type)) {
                BigInteger[] sourceRange = integerRange(src);
                BigInteger[] targetRange = integerRange(dst);
                if (sourceRange[0].compareTo(targetRange[0]) < 0 || sourceRange[1].compareTo(targetRange[1]) > 0) {
                    throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
                }
            } else if (("STRING".equals(type) || "BINARY".equals(type))
                    && (src.path("precision").asInt() <= 0 || dst.path("precision").asInt() <= 0
                    || src.path("precision").asInt() > dst.path("precision").asInt())) {
                throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
            } else if ("TIME".equals(type) || "LOCAL_DATETIME".equals(type) || "INSTANT".equals(type)) {
                int sourceDigits = fractionalSecondPrecision(src, source.path("dialect").asText());
                int targetDigits = fractionalSecondPrecision(dst, sink.path("dialect").asText());
                if (sourceDigits < 0 || targetDigits < 0 || sourceDigits > targetDigits) {
                    throw failure(422, "ETL_MAPPING_PRECISION_MISMATCH");
                }
            }
            targets.put(to, from);
        }
        Set<String> sourceKeys = new HashSet<>();
        for (JsonNode key : source.withArray("primaryKeys")) sourceKeys.add(key.asText());
        Set<String> mappedSourceKeys = new HashSet<>();
        for (JsonNode key : sink.withArray("primaryKeys")) {
            String mapped = targets.get(key.asText());
            if (mapped == null || !sourceKeys.contains(mapped) || !mappedSourceKeys.add(mapped)) {
                throw failure(422, "ETL_PRIMARY_KEY_MAPPING_REQUIRED");
            }
        }
        if (!sourceKeys.equals(mappedSourceKeys)) throw failure(422, "ETL_PRIMARY_KEY_MAPPING_REQUIRED");
        for (Map.Entry<String, JsonNode> entry : sinkColumns.entrySet()) {
            JsonNode column = entry.getValue();
            if (!targets.containsKey(entry.getKey()) && !column.path("nullable").asBoolean()
                    && !column.path("defaultPresent").asBoolean() && !column.path("autoIncrement").asBoolean()
                    && !column.path("generated").asBoolean()) throw failure(422, "ETL_REQUIRED_TARGET_COLUMN");
        }
    }

    static int fractionalSecondPrecision(JsonNode column, String dialect) {
        int scale = column.path("scale").asInt();
        if (!"MYSQL".equals(dialect)) return scale >= 0 && scale <= 9 ? scale : -1;
        String typeName = column.path("typeName").asText().toUpperCase(Locale.ROOT);
        int base = "TIME".equals(typeName) ? 8 : "DATETIME".equals(typeName) || "TIMESTAMP".equals(typeName) ? 19 : -1;
        if (base < 0) return -1;
        // Connector/J getColumns preserves fractional seconds in COLUMN_SIZE, not DECIMAL_DIGITS.
        int precision = column.path("precision").asInt();
        int digits = precision == base ? 0 : precision >= base + 2 && precision <= base + 7 ? precision - base - 1 : -1;
        return digits >= 0 && (scale == 0 || scale == digits) ? digits : -1;
    }

    private static Map<String, JsonNode> columns(ObjectNode table) {
        Map<String, JsonNode> columns = new LinkedHashMap<>();
        for (JsonNode column : table.withArray("columns")) columns.put(column.path("name").asText(), column);
        for (JsonNode key : table.withArray("primaryKeys")) {
            if (!columns.containsKey(key.asText())) throw failure(422, "ETL_INVALID_PRIMARY_KEY");
        }
        return columns;
    }

    private static BigInteger[] integerRange(JsonNode column) {
        int type = column.path("sqlType").asInt();
        int bits = type == Types.TINYINT ? 8 : type == Types.SMALLINT ? 16 : type == Types.INTEGER ? 32 : 64;
        boolean unsigned = column.path("unsigned").asBoolean();
        BigInteger limit = BigInteger.ONE.shiftLeft(unsigned ? bits : bits - 1);
        return new BigInteger[]{unsigned ? BigInteger.ZERO : limit.negate(), limit.subtract(BigInteger.ONE)};
    }

    private static String logicalType(String dialect, int type, String typeName, int precision) {
        String name = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
        if (type == Types.BIGINT && name.contains("UNSIGNED")) return "DECIMAL";
        switch (type) {
            case Types.BOOLEAN: return "BOOLEAN";
            case Types.BIT: return precision <= 1 ? "BOOLEAN" : "BINARY";
            case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: case Types.BIGINT: return "INT64";
            case Types.DECIMAL: case Types.NUMERIC: return "DECIMAL";
            case Types.CHAR: case Types.VARCHAR: case Types.LONGVARCHAR:
            case Types.NCHAR: case Types.NVARCHAR: case Types.LONGNVARCHAR: case Types.CLOB: case Types.NCLOB: return "STRING";
            case Types.BINARY: case Types.VARBINARY: case Types.LONGVARBINARY: case Types.BLOB: return "BINARY";
            case Types.DATE: return "DATE";
            case Types.TIME: return "TIME";
            case Types.TIMESTAMP: return name.contains("TIMESTAMPTZ")
                    || ("MYSQL".equals(dialect) && name.equals("TIMESTAMP")) ? "INSTANT" : "LOCAL_DATETIME";
            case Types.TIMESTAMP_WITH_TIMEZONE: return "INSTANT";
            default: return "UNSUPPORTED";
        }
    }

    private static String pattern(String identifier, String escape) {
        if (escape == null || escape.isEmpty()) {
            if (identifier.contains("_") || identifier.contains("%")) throw failure(422, "ETL_METADATA_PATTERN_UNSAFE");
            return identifier;
        }
        return identifier.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private static CompilationException failure(int status, String code) { return new CompilationException(status, code); }

    static final class ServerIdentity {
        final String serverIdentity;
        final String tableIdentity;
        ServerIdentity(String serverIdentity, String tableIdentity) {
            this.serverIdentity = serverIdentity;
            this.tableIdentity = tableIdentity;
        }
    }

    public static final class CompilationException extends RuntimeException {
        private final int status;
        private final String code;
        private CompilationException(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
        public int getStatus() { return status; }
        public String getCode() { return code; }
    }
}
