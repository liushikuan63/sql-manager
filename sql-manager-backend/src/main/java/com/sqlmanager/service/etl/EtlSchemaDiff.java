package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * EXP-14A pure schema diff under {@code schema-policy-v1}.
 *
 * <p>Only SOURCE and SINK nodes carry a schema. Each node schema is the normalized ordered field
 * list of the frozen plan: {@code plan.source}, every {@code plan.sources[]} and {@code plan.sink}
 * for JDBC tables, or {@code plan.outputFields} when a FILE_SINK freezes a record schema instead of
 * target columns.</p>
 *
 * <p>A descriptor property that is absent means "not declared" and never equals an explicit JSON
 * null. {@code schema_hash} is {@code sha256(canonical(fields_json))}, the {@code recordSchemaHash}
 * precedent. This class performs no I/O, reads no clock and never opens a worker or a database.</p>
 *
 * <p>One table ambiguity is resolved conservatively: the policy lists both "integer digits shrink
 * -&gt; INCOMPATIBLE" and "scale grows while integer digits shrink -&gt; REVIEW_REQUIRED
 * SCALE_WIDENED". When both statements match, both codes are emitted and the verdict is the maximum
 * severity (INCOMPATIBLE).</p>
 */
public final class EtlSchemaDiff {
    public static final String POLICY_VERSION = "schema-policy-v1";
    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 500;
    public static final String COMPATIBLE = "COMPATIBLE";
    public static final String REVIEW_REQUIRED = "REVIEW_REQUIRED";
    public static final String INCOMPATIBLE = "INCOMPATIBLE";
    public static final String SOURCE = "SOURCE";
    public static final String SINK = "SINK";

    static final String MISSING = EtlPromotionDiff.MISSING;
    private static final int MAX_PRECISION = 1000;
    private static final int MAX_LENGTH = 1048576;
    private static final List<String> TIME_TYPES = Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT");
    private static final List<String> SIZE_ATTRIBUTES =
            Arrays.asList("precision", "scale", "maxLength", "fractionalSecondPrecision");
    private static final Set<String> SOURCE_KINDS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("JDBC_SOURCE", "FILE_SOURCE", "HTTP_SOURCE")));
    private static final Set<String> SINK_KINDS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("JDBC_SINK", "FILE_SINK",
                    EtlRouteOutboundContract.KAFKA_SINK,
                    EtlRouteOutboundContract.RABBITMQ_SINK,
                    EtlRouteOutboundContract.ROCKETMQ_SINK,
                    EtlRouteOutboundContract.HTTP_SINK,
                    EtlRouteOutboundContract.ELASTICSEARCH_SINK,
                    EtlRouteOutboundContract.REDIS_SINK,
                    EtlRouteOutboundContract.OBJECT_STORAGE_SINK)));

    private EtlSchemaDiff() { }

    // ------------------------------------------------------------------ node schemas

    /**
     * Resolves one schema per schema-bearing node of a frozen snapshot definition.
     *
     * <p>{@code strict} is used by the read-only endpoint: a definition that declares SOURCE/SINK
     * nodes while no schema can be resolved is {@code ETL_SCHEMA_DIFF_UNSUPPORTED}. The publication
     * path passes {@code false} so a legacy snapshot that predates frozen plans still publishes and
     * simply carries no schema rows.</p>
     */
    public static Map<String, NodeSchema> schemas(JsonNode snapshot, boolean strict) {
        Map<String, NodeSchema> result = new TreeMap<String, NodeSchema>();
        JsonNode nodes = snapshot == null ? null : snapshot.path("definition").path("nodes");
        if (nodes == null || !nodes.isArray()) {
            if (strict) { throw unsupported(); }
            return result;
        }
        Map<String, PlanTable> tables = planTables(snapshot.path("plan"));
        int declared = 0;
        for (JsonNode node : nodes) {
            String kind = node.path("kind").asText("");
            String role = SOURCE_KINDS.contains(kind) ? SOURCE : (SINK_KINDS.contains(kind) ? SINK : null);
            if (role == null) { continue; }
            declared++;
            String nodeId = node.path("id").asText("");
            PlanTable table = tables.get(nodeId);
            if (nodeId.isEmpty() || table == null || table.fields == null) { continue; }
            ArrayNode fields = normalize(table, role);
            if (fields == null) { continue; }
            result.put(nodeId, new NodeSchema(nodeId, role, fields));
        }
        if (strict && declared > 0 && result.isEmpty()) { throw unsupported(); }
        return result;
    }

    private static EtlFlowException unsupported() {
        return new EtlFlowException("ETL_SCHEMA_DIFF_UNSUPPORTED", 422);
    }

    private static Map<String, PlanTable> planTables(JsonNode plan) {
        Map<String, PlanTable> tables = new LinkedHashMap<String, PlanTable>();
        if (plan == null || !plan.isObject()) { return tables; }
        table(tables, plan.get("source"));
        JsonNode sources = plan.get("sources");
        if (sources != null && sources.isArray()) {
            for (JsonNode item : sources) { table(tables, item); }
        }
        PlanTable sink = table(tables, plan.get("sink"));
        // A FILE_SINK freezes a record schema (plan.outputFields) instead of target columns.
        if (sink != null && sink.fields == null) {
            JsonNode output = plan.get("outputFields");
            if (output != null && output.isArray()) {
                sink.fields = output;
                sink.jdbc = false;
            }
        }
        // EXP-11D: a v6 plan freezes one entry per sink; without this every sink but one would be
        // silently absent from the version schema summary.
        JsonNode manySinks = plan.get("sinks");
        if (manySinks != null && manySinks.isArray()) {
            for (JsonNode item : manySinks) { table(tables, item); }
        }
        return tables;
    }

    private static PlanTable table(Map<String, PlanTable> tables, JsonNode table) {
        if (table == null || !table.isObject()) { return null; }
        String nodeId = table.path("nodeId").asText("");
        if (nodeId.isEmpty()) { return null; }
        PlanTable result = new PlanTable();
        result.dialect = table.path("dialect").asText("");
        result.primaryKeys = table.path("primaryKeys");
        JsonNode fields = table.get("fields");
        JsonNode columns = table.get("columns");
        if (fields != null && fields.isArray()) {
            result.fields = fields;
            result.jdbc = false;
        } else if (columns != null && columns.isArray()) {
            result.fields = columns;
            result.jdbc = true;
        }
        tables.put(nodeId, result);
        return result;
    }

    /** Fixed descriptor order, so the canonical hash and the displayed JSON text are stable. */
    private static ArrayNode normalize(PlanTable table, String role) {
        ArrayNode fields = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new HashSet<String>();
        Set<String> keys = primaryKeys(table.primaryKeys);
        for (JsonNode column : table.fields) {
            String name = column.path("name").asText("");
            if (name.isEmpty() || !names.add(name)) { return null; }
            String type = column.path("type").asText("UNSUPPORTED");
            ObjectNode field = JsonNodeFactory.instance.objectNode();
            field.put("name", name);
            field.put("type", type);
            field.put("nullable", column.path("nullable").asBoolean(false));
            if (table.jdbc) {
                if ("DECIMAL".equals(type)) {
                    int precision = column.path("precision").asInt(0);
                    if (precision >= 1) {
                        field.put("precision", precision);
                        field.put("scale", Math.max(0, Math.min(column.path("scale").asInt(0), precision)));
                    }
                } else if ("STRING".equals(type) || "BINARY".equals(type)) {
                    int precision = column.path("precision").asInt(0);
                    if (precision >= 1) { field.put("maxLength", Math.min(MAX_LENGTH, precision)); }
                } else if (TIME_TYPES.contains(type)) {
                    int digits = EtlJdbcCompiler.fractionalSecondPrecision(column, table.dialect);
                    if (digits >= 0 && digits <= 9) { field.put("fractionalSecondPrecision", digits); }
                }
                if (SINK.equals(role) && keys.contains(name)) { field.put("primaryKey", true); }
                if (column.path("unsigned").asBoolean(false)) { field.put("unsigned", true); }
                if (column.path("generated").asBoolean(false)) { field.put("generated", true); }
            } else {
                if ("DECIMAL".equals(type) && column.hasNonNull("precision")) {
                    field.put("precision", column.path("precision").asInt());
                    if (column.hasNonNull("scale")) { field.put("scale", column.path("scale").asInt()); }
                } else if (("STRING".equals(type) || "BINARY".equals(type)) && column.hasNonNull("maxLength")) {
                    field.put("maxLength", Math.min(MAX_LENGTH, column.path("maxLength").asInt()));
                } else if (TIME_TYPES.contains(type) && column.hasNonNull("fractionalSecondPrecision")) {
                    field.put("fractionalSecondPrecision", column.path("fractionalSecondPrecision").asInt());
                }
            }
            fields.add(field);
        }
        return fields;
    }

    private static Set<String> primaryKeys(JsonNode keys) {
        Set<String> names = new LinkedHashSet<String>();
        if (keys != null && keys.isArray()) {
            for (JsonNode key : keys) { if (key.isTextual()) { names.add(key.textValue()); } }
        }
        return names;
    }

    // ------------------------------------------------------------------ comparison

    /**
     * Compares baseline and candidate node schemas.
     *
     * <p>{@code changes} is the display list capped by {@code limit}; {@code byNode} and the verdicts
     * come from the complete comparison, so a truncated display can never hide an INCOMPATIBLE
     * change from a publication decision.</p>
     */
    public static Result compare(Map<String, NodeSchema> base, Map<String, NodeSchema> candidate, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        List<Map<String, Object>> changes = new ArrayList<Map<String, Object>>();
        Map<String, List<Map<String, Object>>> byNode = new LinkedHashMap<String, List<Map<String, Object>>>();
        Map<String, String> nodeVerdicts = new LinkedHashMap<String, String>();
        boolean truncated = false;
        TreeSet<String> ids = new TreeSet<String>();
        ids.addAll(base.keySet());
        ids.addAll(candidate.keySet());
        for (String nodeId : ids) {
            NodeSchema before = base.get(nodeId);
            NodeSchema after = candidate.get(nodeId);
            List<Change> local = new ArrayList<Change>();
            if (before == null) {
                local.add(new Change(0, change(nodeId, after.nodeRole, "NODE_ADDED", "/",
                        MISSING, describe(after), COMPATIBLE)));
            } else if (after == null) {
                local.add(new Change(0, change(nodeId, before.nodeRole, "NODE_REMOVED", "/",
                        describe(before), MISSING, INCOMPATIBLE)));
            } else {
                compareFields(before, after, local);
                Collections.sort(local, ORDER);
            }
            List<Map<String, Object>> bodies = new ArrayList<Map<String, Object>>();
            for (Change item : local) {
                bodies.add(item.body);
                if (changes.size() < limit) { changes.add(item.body); }
                else { truncated = true; }
            }
            byNode.put(nodeId, bodies);
            nodeVerdicts.put(nodeId, verdictOf(bodies));
        }
        List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>();
        for (NodeSchema schema : candidate.values()) { nodes.add(schema.describe()); }
        String verdict = COMPATIBLE;
        for (String nodeVerdict : nodeVerdicts.values()) {
            if (INCOMPATIBLE.equals(nodeVerdict)) { verdict = INCOMPATIBLE; break; }
            if (REVIEW_REQUIRED.equals(nodeVerdict)) { verdict = REVIEW_REQUIRED; }
        }
        return new Result(verdict, nodes, changes, byNode, nodeVerdicts, truncated);
    }

    /**
     * A first publication has no baseline: the contract fixes verdict COMPATIBLE and an empty change
     * list, while the candidate schemas are still frozen so the next publication has something to
     * compare against.
     */
    public static Result firstPublication(Map<String, NodeSchema> candidate) {
        Map<String, List<Map<String, Object>>> byNode = new LinkedHashMap<String, List<Map<String, Object>>>();
        Map<String, String> nodeVerdicts = new LinkedHashMap<String, String>();
        List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>();
        for (NodeSchema schema : candidate.values()) {
            byNode.put(schema.nodeId, new ArrayList<Map<String, Object>>());
            nodeVerdicts.put(schema.nodeId, COMPATIBLE);
            nodes.add(schema.describe());
        }
        return new Result(COMPATIBLE, nodes, new ArrayList<Map<String, Object>>(), byNode, nodeVerdicts, false);
    }

    private static final Comparator<Change> ORDER = new Comparator<Change>() {
        @Override
        public int compare(Change left, Change right) {
            if (left.index != right.index) { return left.index < right.index ? -1 : 1; }
            return left.code.compareTo(right.code);
        }
    };

    private static void compareFields(NodeSchema before, NodeSchema after, List<Change> out) {
        List<String> baseNames = new ArrayList<String>(before.byName.keySet());
        List<String> candidateNames = new ArrayList<String>(after.byName.keySet());
        Set<String> baseSet = new LinkedHashSet<String>(baseNames);
        Set<String> candidateSet = new LinkedHashSet<String>(candidateNames);
        for (int index = 0; index < baseNames.size(); index++) {
            String name = baseNames.get(index);
            if (candidateSet.contains(name)) { continue; }
            out.add(new Change(index, change(after.nodeId, after.nodeRole, "FIELD_REMOVED", pointer(index),
                    text(before.byName.get(name)), MISSING, INCOMPATIBLE)));
        }
        int displaced = firstDisplaced(baseSet, candidateNames);
        for (int index = 0; index < candidateNames.size(); index++) {
            String name = candidateNames.get(index);
            if (baseSet.contains(name)) { continue; }
            String severity = displaced < 0 ? COMPATIBLE : REVIEW_REQUIRED;
            out.add(new Change(index, change(after.nodeId, after.nodeRole, "FIELD_ADDED", pointer(index),
                    MISSING, text(after.byName.get(name)), severity)));
        }
        int orderIndex = orderBreak(baseSet, candidateSet, baseNames, candidateNames);
        if (orderIndex < 0) { orderIndex = displaced; }
        if (orderIndex >= 0) {
            String name = candidateNames.get(orderIndex);
            JsonNode baseField = orderIndex < baseNames.size() ? before.byName.get(baseNames.get(orderIndex)) : null;
            out.add(new Change(orderIndex, change(after.nodeId, after.nodeRole, "ORDER_CHANGED", pointer(orderIndex),
                    baseField == null ? MISSING : text(baseField), text(after.byName.get(name)), REVIEW_REQUIRED)));
        }
        for (int index = 0; index < candidateNames.size(); index++) {
            String name = candidateNames.get(index);
            if (!baseSet.contains(name)) { continue; }
            compareAttributes(after.nodeId, after.nodeRole, before.byName.get(name), after.byName.get(name),
                    index, candidateNames.size(), out);
        }
    }

    /** First candidate index holding an inserted field that is not a trailing append. */
    private static int firstDisplaced(Set<String> baseSet, List<String> candidateNames) {
        int lastSurvivor = -1;
        for (int index = 0; index < candidateNames.size(); index++) {
            if (baseSet.contains(candidateNames.get(index))) { lastSurvivor = index; }
        }
        for (int index = 0; index < candidateNames.size(); index++) {
            if (!baseSet.contains(candidateNames.get(index)) && index < lastSurvivor) { return index; }
        }
        return -1;
    }

    /** First candidate index where surviving fields no longer keep their baseline relative order. */
    private static int orderBreak(Set<String> baseSet, Set<String> candidateSet,
                                  List<String> baseNames, List<String> candidateNames) {
        List<String> baseSurvivors = new ArrayList<String>();
        for (String name : baseNames) { if (candidateSet.contains(name)) { baseSurvivors.add(name); } }
        List<String> candidateSurvivors = new ArrayList<String>();
        for (String name : candidateNames) { if (baseSet.contains(name)) { candidateSurvivors.add(name); } }
        if (baseSurvivors.equals(candidateSurvivors)) { return -1; }
        int seen = 0;
        for (int index = 0; index < candidateNames.size(); index++) {
            String name = candidateNames.get(index);
            if (!baseSet.contains(name)) { continue; }
            if (!name.equals(baseSurvivors.get(seen))) { return index; }
            seen++;
        }
        return -1;
    }

    private static void compareAttributes(String nodeId, String nodeRole, JsonNode before, JsonNode after,
                                          int index, int fieldCount, List<Change> out) {
        if (!before.path("type").asText("").equals(after.path("type").asText(""))) {
            out.add(new Change(index, change(nodeId, nodeRole, "TYPE_CHANGED", pointer(index),
                    text(before), text(after), INCOMPATIBLE)));
            return;
        }
        String type = after.path("type").asText("");
        JsonNode baseNullable = before.get("nullable");
        JsonNode candidateNullable = after.get("nullable");
        if (baseNullable != null && candidateNullable != null
                && baseNullable.isBoolean() && candidateNullable.isBoolean()) {
            if (baseNullable.booleanValue() != candidateNullable.booleanValue()) {
                out.add(new Change(index, candidateNullable.booleanValue()
                        ? change(nodeId, nodeRole, "NULLABILITY_RELAXED", pointer(index),
                                text(before), text(after), COMPATIBLE)
                        : change(nodeId, nodeRole, "NULLABILITY_TIGHTENED", pointer(index),
                                text(before), text(after), INCOMPATIBLE)));
            }
        } else if (!sameValue(baseNullable, candidateNullable)) {
            out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                    text(before), text(after), REVIEW_REQUIRED)));
        }
        if ("DECIMAL".equals(type)) {
            compareDecimal(nodeId, nodeRole, before, after, index, out);
        } else if ("STRING".equals(type) || "BINARY".equals(type)) {
            compareLength(nodeId, nodeRole, before, after, index, out);
        } else if (TIME_TYPES.contains(type)) {
            compareFraction(nodeId, nodeRole, before, after, index, out);
        } else {
            compareUnused(nodeId, nodeRole, before, after, index, out);
        }
        boolean baseKey = before.path("primaryKey").asBoolean(false);
        boolean candidateKey = after.path("primaryKey").asBoolean(false);
        if (!baseKey && candidateKey) {
            out.add(new Change(index, change(nodeId, nodeRole, "PRIMARY_KEY_ADDED", pointer(index),
                    text(before), text(after), index == fieldCount - 1 ? COMPATIBLE : REVIEW_REQUIRED)));
        } else if (baseKey && !candidateKey) {
            out.add(new Change(index, change(nodeId, nodeRole, "PRIMARY_KEY_REMOVED", pointer(index),
                    text(before), text(after), INCOMPATIBLE)));
        }
        for (String attribute : Arrays.asList("unsigned", "generated")) {
            boolean baseValue = before.path(attribute).asBoolean(false);
            boolean candidateValue = after.path(attribute).asBoolean(false);
            if (!baseValue && candidateValue) {
                out.add(new Change(index, change(nodeId, nodeRole, "UNSUPPORTED_ATTRIBUTE", pointer(index),
                        text(before), text(after), INCOMPATIBLE)));
            } else if (baseValue && !candidateValue) {
                out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                        text(before), text(after), REVIEW_REQUIRED)));
            }
        }
    }

    private static void compareDecimal(String nodeId, String nodeRole, JsonNode before, JsonNode after,
                                       int index, List<Change> out) {
        JsonNode basePrecision = before.get("precision");
        JsonNode baseScale = before.get("scale");
        JsonNode candidatePrecision = after.get("precision");
        JsonNode candidateScale = after.get("scale");
        if (basePrecision == null || baseScale == null || candidatePrecision == null || candidateScale == null) {
            if (!sameValue(basePrecision, candidatePrecision) || !sameValue(baseScale, candidateScale)) {
                out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                        text(before), text(after), REVIEW_REQUIRED)));
            }
            return;
        }
        int precisionBefore = basePrecision.asInt();
        int scaleBefore = baseScale.asInt();
        int precisionAfter = candidatePrecision.asInt();
        int scaleAfter = candidateScale.asInt();
        int integerBefore = precisionBefore - scaleBefore;
        int integerAfter = precisionAfter - scaleAfter;
        if (precisionAfter == precisionBefore && scaleAfter == scaleBefore) { return; }
        if (precisionAfter < precisionBefore || scaleAfter < scaleBefore || integerAfter < integerBefore) {
            out.add(new Change(index, change(nodeId, nodeRole, "PRECISION_NARROWED", pointer(index),
                    text(before), text(after), INCOMPATIBLE)));
        }
        if (scaleAfter > scaleBefore && integerAfter < integerBefore) {
            out.add(new Change(index, change(nodeId, nodeRole, "SCALE_WIDENED", pointer(index),
                    text(before), text(after), REVIEW_REQUIRED)));
        }
        if (precisionAfter > MAX_PRECISION) {
            out.add(new Change(index, change(nodeId, nodeRole, "PRECISION_LIMIT", pointer(index),
                    text(before), text(after), REVIEW_REQUIRED)));
        }
        if (integerAfter >= integerBefore && scaleAfter >= scaleBefore && precisionAfter >= precisionBefore) {
            out.add(new Change(index, change(nodeId, nodeRole, "PRECISION_WIDENED", pointer(index),
                    text(before), text(after), COMPATIBLE)));
        }
    }

    private static void compareLength(String nodeId, String nodeRole, JsonNode before, JsonNode after,
                                      int index, List<Change> out) {
        JsonNode baseLength = before.get("maxLength");
        JsonNode candidateLength = after.get("maxLength");
        if (baseLength == null || candidateLength == null) {
            if (!sameValue(baseLength, candidateLength)) {
                out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                        text(before), text(after), REVIEW_REQUIRED)));
            }
            return;
        }
        if (candidateLength.asInt() > baseLength.asInt()) {
            out.add(new Change(index, change(nodeId, nodeRole, "LENGTH_WIDENED", pointer(index),
                    text(before), text(after), COMPATIBLE)));
        } else if (candidateLength.asInt() < baseLength.asInt()) {
            out.add(new Change(index, change(nodeId, nodeRole, "LENGTH_NARROWED", pointer(index),
                    text(before), text(after), INCOMPATIBLE)));
        }
    }

    private static void compareFraction(String nodeId, String nodeRole, JsonNode before, JsonNode after,
                                        int index, List<Change> out) {
        JsonNode baseDigits = before.get("fractionalSecondPrecision");
        JsonNode candidateDigits = after.get("fractionalSecondPrecision");
        if (baseDigits == null || candidateDigits == null) {
            if (!sameValue(baseDigits, candidateDigits)) {
                out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                        text(before), text(after), REVIEW_REQUIRED)));
            }
            return;
        }
        if (candidateDigits.asInt() > baseDigits.asInt()) {
            out.add(new Change(index, change(nodeId, nodeRole, "FRACTION_WIDENED", pointer(index),
                    text(before), text(after), COMPATIBLE)));
        } else if (candidateDigits.asInt() < baseDigits.asInt()) {
            out.add(new Change(index, change(nodeId, nodeRole, "FRACTION_NARROWED", pointer(index),
                    text(before), text(after), INCOMPATIBLE)));
        }
    }

    /** Types without a size attribute: only a declared/undeclared mismatch is worth a review. */
    private static void compareUnused(String nodeId, String nodeRole, JsonNode before, JsonNode after,
                                      int index, List<Change> out) {
        for (String attribute : SIZE_ATTRIBUTES) {
            if (!sameValue(before.get(attribute), after.get(attribute))) {
                out.add(new Change(index, change(nodeId, nodeRole, "ATTRIBUTE_CHANGED", pointer(index),
                        text(before), text(after), REVIEW_REQUIRED)));
                return;
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Maximum severity of a change list; INCOMPATIBLE &gt; REVIEW_REQUIRED &gt; COMPATIBLE. */
    public static String verdictOf(List<Map<String, Object>> changes) {
        String verdict = COMPATIBLE;
        for (Map<String, Object> change : changes) {
            String severity = (String) change.get("severity");
            if (INCOMPATIBLE.equals(severity)) { return INCOMPATIBLE; }
            if (REVIEW_REQUIRED.equals(severity)) { verdict = REVIEW_REQUIRED; }
        }
        return verdict;
    }

    private static boolean sameValue(JsonNode before, JsonNode after) {
        if (before == null || after == null) { return before == after; }
        return canonicalText(before).equals(canonicalText(after));
    }

    private static String canonicalText(JsonNode value) {
        return EtlPromotionDiff.stringify(EtlGraphContract.canonical(value));
    }

    /** {@code ∅} for an undeclared property, {@code null} for JSON null, else canonical JSON text. */
    static String text(JsonNode descriptor) {
        return descriptor == null ? MISSING : canonicalText(descriptor);
    }

    private static String describe(NodeSchema schema) {
        return canonicalText(schema.describeNode());
    }

    private static String pointer(int index) {
        return "/" + index;
    }

    private static Map<String, Object> change(String nodeId, String nodeRole, String code, String path,
                                              String before, String after, String severity) {
        Map<String, Object> change = new LinkedHashMap<String, Object>();
        change.put("nodeId", nodeId);
        change.put("nodeRole", nodeRole);
        change.put("code", code);
        change.put("path", path);
        change.put("before", before);
        change.put("after", after);
        change.put("severity", severity);
        return change;
    }

    /** Ordered per-node schema of one published snapshot or of one compiled candidate. */
    public static final class NodeSchema {
        public final String nodeId;
        public final String nodeRole;
        public final String schemaHash;
        public final ArrayNode fields;
        final Map<String, JsonNode> byName;

        public NodeSchema(String nodeId, String nodeRole, ArrayNode fields) {
            this.nodeId = nodeId;
            this.nodeRole = nodeRole;
            this.fields = fields;
            this.byName = new LinkedHashMap<String, JsonNode>();
            for (JsonNode field : fields) { byName.put(field.path("name").asText(""), field); }
            this.schemaHash = EtlJdbcCompiler.hash(EtlGraphContract.canonical(fields).toString());
        }

        /** Exact canonical JSON text of the frozen fields; the persisted {@code fields_json}. */
        public String fieldsJson() {
            return EtlGraphContract.canonical(fields).toString();
        }

        public int fieldCount() { return fields.size(); }

        Map<String, Object> describe() {
            Map<String, Object> view = new LinkedHashMap<String, Object>();
            view.put("nodeId", nodeId);
            view.put("nodeRole", nodeRole);
            view.put("schemaHash", schemaHash);
            view.put("fieldCount", fields.size());
            return view;
        }

        ObjectNode describeNode() {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("nodeId", nodeId);
            node.put("nodeRole", nodeRole);
            node.put("schemaHash", schemaHash);
            node.put("fieldCount", fields.size());
            return node;
        }
    }

    /** Comparison result: the capped display list plus the complete per-node grouping. */
    public static final class Result {
        public final String verdict;
        public final List<Map<String, Object>> nodes;
        public final List<Map<String, Object>> changes;
        public final Map<String, List<Map<String, Object>>> byNode;
        public final Map<String, String> nodeVerdicts;
        public final boolean truncated;

        Result(String verdict, List<Map<String, Object>> nodes, List<Map<String, Object>> changes,
               Map<String, List<Map<String, Object>>> byNode, Map<String, String> nodeVerdicts, boolean truncated) {
            this.verdict = verdict;
            this.nodes = nodes;
            this.changes = changes;
            this.byNode = byNode;
            this.nodeVerdicts = nodeVerdicts;
            this.truncated = truncated;
        }

        public int changeCount() {
            int count = 0;
            for (List<Map<String, Object>> node : byNode.values()) { count += node.size(); }
            return count;
        }
    }

    private static final class Change {
        final int index;
        final String code;
        final Map<String, Object> body;

        Change(int index, Map<String, Object> body) {
            this.index = index;
            this.body = body;
            this.code = (String) body.get("code");
        }
    }

    private static final class PlanTable {
        JsonNode fields;
        JsonNode primaryKeys;
        String dialect = "";
        boolean jdbc;
    }
}
