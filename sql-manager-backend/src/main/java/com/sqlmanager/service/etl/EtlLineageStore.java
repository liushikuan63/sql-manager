package com.sqlmanager.service.etl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EXP-14B read-side shaping of a persisted lineage edge set: the up/down transitive closure of one
 * field plus its page. Pure and stateless, so it is unit-testable without a database.
 *
 * <p>The closure is computed on the complete version edge set and pagination is applied afterwards,
 * so a page can never hide an upstream or downstream hop that a later page would reveal. The
 * closure is bounded by the edge count of one version, never by a caller-supplied depth.</p>
 */
public final class EtlLineageStore {
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_PAGE = 1000000;
    public static final int MAX_FIELD_LENGTH = 128;

    private EtlLineageStore() { }

    /** Validated query of one lineage read; every rejected value is a 400 {@code ETL_LINEAGE_INVALID_QUERY}. */
    public static final class Query {
        public final String field;
        public final String direction;
        public final int page;
        public final int pageSize;

        private Query(String field, String direction, int page, int pageSize) {
            this.field = field;
            this.direction = direction;
            this.page = page;
            this.pageSize = pageSize;
        }

        public static Query parse(String field, String direction, int page, int pageSize) {
            String normalizedDirection = direction == null || direction.trim().isEmpty() ? "down" : direction.trim();
            if (!"up".equals(normalizedDirection) && !"down".equals(normalizedDirection)) { throw invalidQuery(); }
            String normalizedField = field == null ? "" : field.trim();
            if (normalizedField.length() > MAX_FIELD_LENGTH || normalizedField.indexOf('\u0000') >= 0) {
                throw invalidQuery();
            }
            if (page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
                throw new EtlFlowException("ETL_INVALID_PAGINATION", 400);
            }
            return new Query(normalizedField, normalizedDirection, page, pageSize);
        }

        private static EtlFlowException invalidQuery() {
            return new EtlFlowException("ETL_LINEAGE_INVALID_QUERY", 400);
        }
    }

    /** One page of the (possibly filtered) edge set plus its exact unpaged size. */
    public static final class Page {
        public final List<EtlLineage.Edge> records;
        public final int total;
        public final boolean truncated;

        private Page(List<EtlLineage.Edge> records, int total, boolean truncated) {
            this.records = records;
            this.total = total;
            this.truncated = truncated;
        }
    }

    /**
     * Selects the requested edges. Without a field the whole version set is returned; with a field
     * only the edges reachable from every vertex holding that field name are returned, following
     * incoming edges for {@code up} and outgoing edges for {@code down}.
     */
    public static Page page(List<EtlLineage.Edge> edges, Query query) {
        List<EtlLineage.Edge> selected = query.field.isEmpty()
                ? new ArrayList<EtlLineage.Edge>(edges)
                : closure(edges, query.field, query.direction);
        int total = selected.size();
        int from = (query.page - 1) * query.pageSize;
        if (from >= total) { return new Page(new ArrayList<EtlLineage.Edge>(), total, false); }
        int to = Math.min(total, from + query.pageSize);
        return new Page(new ArrayList<EtlLineage.Edge>(selected.subList(from, to)), total, to < total);
    }

    /** Transitive closure over the version edge set; a cycle is visited once, never followed forever. */
    static List<EtlLineage.Edge> closure(List<EtlLineage.Edge> edges, String field, String direction) {
        boolean up = "up".equals(direction);
        Set<String> reached = new LinkedHashSet<String>();
        Deque<String> queue = new ArrayDeque<String>();
        for (EtlLineage.Edge edge : edges) {
            String vertex = vertex(up ? edge.toNode : edge.fromNode, up ? edge.toField : edge.fromField);
            if (field.equals(up ? edge.toField : edge.fromField) && reached.add(vertex)) { queue.add(vertex); }
        }
        Map<String, List<EtlLineage.Edge>> incoming = new LinkedHashMap<String, List<EtlLineage.Edge>>();
        Map<String, List<EtlLineage.Edge>> outgoing = new LinkedHashMap<String, List<EtlLineage.Edge>>();
        for (EtlLineage.Edge edge : edges) {
            index(incoming, vertex(edge.toNode, edge.toField), edge);
            index(outgoing, vertex(edge.fromNode, edge.fromField), edge);
        }
        Set<EtlLineage.Edge> used = new LinkedHashSet<EtlLineage.Edge>();
        while (!queue.isEmpty()) {
            String vertex = queue.poll();
            List<EtlLineage.Edge> candidates = up ? incoming.get(vertex) : outgoing.get(vertex);
            if (candidates == null) { continue; }
            for (EtlLineage.Edge edge : candidates) {
                used.add(edge);
                String next = up ? vertex(edge.fromNode, edge.fromField) : vertex(edge.toNode, edge.toField);
                if (reached.add(next)) { queue.add(next); }
            }
        }
        return new ArrayList<EtlLineage.Edge>(used);
    }

    /** Response body shared by the flow and run endpoints; {@code records} is always an array. */
    public static Map<String, Object> response(String flowId, String versionId, Object versionNo, String snapshotHash,
                                               String state, String reason, int edgeCount, Query query, Page page) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("flowId", flowId);
        body.put("versionId", versionId);
        body.put("versionNo", versionNo);
        body.put("snapshotHash", snapshotHash);
        body.put("policyVersion", EtlLineage.POLICY_VERSION);
        body.put("state", state);
        body.put("reason", reason);
        body.put("edgeCount", edgeCount);
        body.put("field", query.field.isEmpty() ? null : query.field);
        body.put("direction", query.direction);
        body.put("page", query.page);
        body.put("pageSize", query.pageSize);
        body.put("total", page.total);
        body.put("truncated", page.truncated);
        List<Map<String, Object>> records = new ArrayList<Map<String, Object>>();
        for (EtlLineage.Edge edge : page.records) {
            Map<String, Object> record = new LinkedHashMap<String, Object>();
            record.put("fromNode", edge.fromNode);
            record.put("fromField", edge.fromField);
            record.put("toNode", edge.toNode);
            record.put("toField", edge.toField);
            record.put("edgeKind", edge.kind);
            record.put("collectionState", state);
            records.add(record);
        }
        body.put("records", records);
        return body;
    }

    private static void index(Map<String, List<EtlLineage.Edge>> index, String vertex, EtlLineage.Edge edge) {
        List<EtlLineage.Edge> bucket = index.get(vertex);
        if (bucket == null) { bucket = new ArrayList<EtlLineage.Edge>(); index.put(vertex, bucket); }
        bucket.add(edge);
    }

    private static String vertex(String node, String field) {
        return node + '\u0000' + field;
    }
}
