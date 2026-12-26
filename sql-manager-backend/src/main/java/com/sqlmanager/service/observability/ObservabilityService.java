package com.sqlmanager.service.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.DoubleSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * P6 Observability service: SSE live log hub with secret redaction,
 * Prometheus metrics exporter, dashboard trend aggregation, and cross-job DAG graph.
 */
@Slf4j
@Service
public class ObservabilityService {

    private static final int MAX_BUFFERED_LINES_PER_RUN = 500;
    private static final int MAX_TRACKED_RUN_BUFFERS = 256;
    private static final int SLOW_NODE_LIMIT = 10;
    private static final ObjectMapper SUMMARY_MAPPER = new ObjectMapper();
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|apikey|api_key|authorization)\\s*([=:]\\s*)([^\\s,;\"']+)"
    );

    private final JdbcTemplate jdbcTemplate;
    private final Map<String, List<Map<String, Object>>> runLogBuffers = Collections.synchronizedMap(
            new LinkedHashMap<String, List<Map<String, Object>>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<Map<String, Object>>> eldest) {
                    return size() > MAX_TRACKED_RUN_BUFFERS;
                }
            }
    );
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> runEmitters = new ConcurrentHashMap<>();

    public ObservabilityService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public SseEmitter subscribeRunLogs(String runId) {
        return subscribeRunLogs(runId, 0L);
    }

    public SseEmitter subscribeRunLogs(String runId, long afterSeq) {
        SseEmitter emitter = new SseEmitter(300_000L);
        CopyOnWriteArrayList<SseEmitter> list = runEmitters.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> {
            list.remove(emitter);
            if (list.isEmpty()) {
                runEmitters.remove(runId, list);
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Replay existing buffered/persisted events strictly after afterSeq for late joiners
        List<Map<String, Object>> history = getRunLogs(runId, afterSeq);
        for (Map<String, Object> evt : history) {
            try {
                emitter.send(SseEmitter.event().name("log").data(evt));
            } catch (IOException e) {
                cleanup.run();
                break;
            }
        }
        return emitter;
    }

    public Map<String, Object> publishRunLog(String runId, String level, String nodeId, String message) {
        String safeLevel = level == null ? "INFO" : level.toUpperCase(Locale.ROOT);
        String safeNode = nodeId == null ? "" : nodeId;
        String safeMessage = redactSecrets(message == null ? "" : message);
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("runId", runId);
        evt.put("level", safeLevel);
        evt.put("nodeId", safeNode);
        evt.put("message", safeMessage);
        evt.put("timestamp", Instant.now().toString());

        List<Map<String, Object>> buf;
        synchronized (runLogBuffers) {
            buf = runLogBuffers.get(runId);
            if (buf == null) {
                buf = Collections.synchronizedList(new ArrayList<>());
                runLogBuffers.put(runId, buf);
            }
        }
        long seqNo;
        synchronized (buf) {
            long prevSeq = buf.isEmpty() ? 0L : toLong(buf.get(buf.size() - 1).get("seqNo"));
            long nextSeq = prevSeq + 1L;
            try {
                Long maxSeq = jdbcTemplate.queryForObject(
                        "SELECT COALESCE(MAX(seq_no), 0) FROM t_etl_run_log WHERE run_id = ?", Long.class, runId);
                long dbNext = (maxSeq == null ? 0L : maxSeq) + 1L;
                if (dbNext > nextSeq) {
                    nextSeq = dbNext;
                }
                jdbcTemplate.update(
                        "INSERT INTO t_etl_run_log (run_id, seq_no, level, node_id, message, created_at) VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)",
                        runId, nextSeq, safeLevel, safeNode, safeMessage);
            } catch (Exception ignored) {
                // Fallback to monotonic in-memory sequence when v12 log table is absent.
            }
            seqNo = nextSeq;
            evt.put("seqNo", seqNo);
            if (buf.size() >= MAX_BUFFERED_LINES_PER_RUN) {
                buf.remove(0);
            }
            buf.add(evt);
        }

        CopyOnWriteArrayList<SseEmitter> emitters = runEmitters.get(runId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name("log").data(evt));
                } catch (Exception ex) {
                    emitters.remove(emitter);
                }
            }
        }
        return evt;
    }

    public void recordNodeMetric(String runId, String nodeId, long rowsRead, long rowsWritten, long durationMs) {
        if (runId == null || runId.trim().isEmpty()) {
            return;
        }
        String safeNode = (nodeId == null || nodeId.trim().isEmpty()) ? "pipeline" : nodeId.trim();
        try {
            jdbcTemplate.update(
                    "INSERT INTO t_etl_node_metric (run_id, node_id, rows_in, rows_out, duration_ms, created_at) VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)",
                    runId, safeNode, Math.max(0L, rowsRead), Math.max(0L, rowsWritten), Math.max(0L, durationMs));
        } catch (Exception ignored) {
            // t_etl_node_metric may not exist in legacy/lightweight test schemas
        }
    }

    public List<Map<String, Object>> getRunLogs(String runId) {
        return getRunLogs(runId, 0L);
    }

    public List<Map<String, Object>> getRunLogs(String runId, long afterSeq) {
        long cursor = Math.max(0L, afterSeq);
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT run_id, seq_no, level, node_id, message, created_at FROM t_etl_run_log WHERE run_id = ? AND seq_no > ? ORDER BY seq_no ASC",
                    runId, cursor);
            if (!rows.isEmpty()) {
                List<Map<String, Object>> persisted = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Map<String, Object> evt = new LinkedHashMap<>();
                    evt.put("runId", String.valueOf(val(row, "run_id")));
                    evt.put("seqNo", toLong(val(row, "seq_no")));
                    evt.put("level", String.valueOf(val(row, "level")));
                    evt.put("nodeId", val(row, "node_id") == null ? "" : String.valueOf(val(row, "node_id")));
                    evt.put("message", val(row, "message") == null ? "" : String.valueOf(val(row, "message")));
                    evt.put("timestamp", String.valueOf(val(row, "created_at")));
                    persisted.add(evt);
                }
                return persisted;
            }
        } catch (Exception ignored) {
            // Fall through to in-memory ring buffer if v12 table is absent.
        }
        List<Map<String, Object>> buf;
        synchronized (runLogBuffers) {
            buf = runLogBuffers.get(runId);
        }
        if (buf != null) {
            synchronized (buf) {
                if (!buf.isEmpty()) {
                    if (cursor == 0L) {
                        return new ArrayList<>(buf);
                    }
                    List<Map<String, Object>> filtered = new ArrayList<>();
                    for (Map<String, Object> evt : buf) {
                        if (toLong(evt.get("seqNo")) > cursor) {
                            filtered.add(evt);
                        }
                    }
                    return filtered;
                }
            }
        }
        return Collections.emptyList();
    }

    public int activeSubscriberCount(String runId) {
        CopyOnWriteArrayList<SseEmitter> list = runEmitters.get(runId);
        return list == null ? 0 : list.size();
    }

    public static String redactSecrets(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return SECRET_PATTERN.matcher(raw).replaceAll("$1$2***");
    }

    /**
     * Generates standard Prometheus exposition format metrics.
     */
    public String buildPrometheusMetrics() {
        StringBuilder sb = new StringBuilder();
        sb.append("# HELP dataforge_etl_runs_total Total ETL runs by status\n");
        sb.append("# TYPE dataforge_etl_runs_total counter\n");
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT status, COUNT(1) AS cnt FROM t_etl_run GROUP BY status"
            );
            for (Map<String, Object> row : rows) {
                String status = String.valueOf(val(row, "status"));
                long cnt = ((Number) val(row, "cnt")).longValue();
                sb.append("dataforge_etl_runs_total{status=\"").append(escapeLabel(status)).append("\"} ").append(cnt).append('\n');
            }
        } catch (Exception ignored) {
            sb.append("dataforge_etl_runs_total{status=\"UNKNOWN\"} 0\n");
        }

        sb.append("# HELP dataforge_etl_alert_deliveries_total Total alert deliveries by status\n");
        sb.append("# TYPE dataforge_etl_alert_deliveries_total counter\n");
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT status, COUNT(1) AS cnt FROM etl_alert_delivery_log GROUP BY status"
            );
            for (Map<String, Object> row : rows) {
                String status = String.valueOf(val(row, "status"));
                long cnt = ((Number) val(row, "cnt")).longValue();
                sb.append("dataforge_etl_alert_deliveries_total{status=\"").append(escapeLabel(status)).append("\"} ").append(cnt).append('\n');
            }
        } catch (Exception ignored) {
            // v11 table may not be initialized in legacy v7 test harnesses
        }

        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        long heapUsed = mem.getHeapMemoryUsage().getUsed();
        long heapMax = mem.getHeapMemoryUsage().getMax();
        sb.append("# HELP dataforge_jvm_heap_used_bytes JVM heap used bytes\n");
        sb.append("# TYPE dataforge_jvm_heap_used_bytes gauge\n");
        sb.append("dataforge_jvm_heap_used_bytes ").append(heapUsed).append('\n');
        sb.append("# HELP dataforge_jvm_heap_max_bytes JVM heap max bytes\n");
        sb.append("# TYPE dataforge_jvm_heap_max_bytes gauge\n");
        sb.append("dataforge_jvm_heap_max_bytes ").append(heapMax).append('\n');
        sb.append("# HELP dataforge_sse_active_log_streams Active SSE log subscriber count\n");
        sb.append("# TYPE dataforge_sse_active_log_streams gauge\n");
        int totalStreams = 0;
        for (CopyOnWriteArrayList<SseEmitter> list : runEmitters.values()) {
            totalStreams += list.size();
        }
        sb.append("dataforge_sse_active_log_streams ").append(totalStreams).append('\n');
        return sb.toString();
    }

    /**
     * Dashboard trend statistics for P6 observability panel.
     */
    public Map<String, Object> getDashboardTrends() {
        Map<String, Object> result = new LinkedHashMap<>();
        long totalRuns = 0;
        long succeededRuns = 0;
        long failedRuns = 0;
        Map<String, Long> statusBreakdown = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT status, COUNT(1) AS cnt FROM t_etl_run GROUP BY status"
            );
            for (Map<String, Object> row : rows) {
                String st = String.valueOf(val(row, "status"));
                long cnt = ((Number) val(row, "cnt")).longValue();
                statusBreakdown.put(st, cnt);
                totalRuns += cnt;
                if ("SUCCEEDED".equalsIgnoreCase(st) || "COMPLETED".equalsIgnoreCase(st)) {
                    succeededRuns += cnt;
                } else if ("FAILED".equalsIgnoreCase(st)) {
                    failedRuns += cnt;
                }
            }
        } catch (Exception ignored) {
            // empty
        }
        double successRate = totalRuns == 0 ? 100.0 : Math.round((succeededRuns * 10000.0) / totalRuns) / 100.0;
        result.put("totalRuns", totalRuns);
        result.put("succeededRuns", succeededRuns);
        result.put("failedRuns", failedRuns);
        result.put("successRate", successRate);
        result.put("statusBreakdown", statusBreakdown);

        long alertCount = 0;
        try {
            Integer c = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM etl_alert_delivery_log", Integer.class);
            alertCount = c == null ? 0 : c;
        } catch (Exception ignored) {
            // empty
        }
        result.put("alertDeliveries", alertCount);
        return result;
    }

    /**
     * R8-B13 (REQ-R8-19): Builds cross-job schedule DAG (nodes + dependency edges)
     * using Kahn topological layering so upstream schedules sit to the left and
     * downstream schedules sit to the right without overlapping grid coordinates.
     */
    public Map<String, Object> getScheduleDag() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Map<String, Map<String, Object>> nodeById = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> flows = jdbcTemplate.queryForList(
                    "SELECT id, name, description, revision FROM t_etl_flow ORDER BY id ASC"
            );
            for (Map<String, Object> flow : flows) {
                String flowId = String.valueOf(val(flow, "id"));
                String name = String.valueOf(val(flow, "name"));
                String nodeId = "flow-" + flowId;
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("id", nodeId);
                node.put("flowId", flowId);
                node.put("label", name);
                node.put("revision", val(flow, "revision"));
                node.put("layer", 0);
                nodes.add(node);
                nodeById.put(nodeId, node);
            }
        } catch (Exception ignored) {
            // empty
        }

        Map<String, List<String>> adjacency = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        for (String id : nodeById.keySet()) {
            adjacency.put(id, new ArrayList<String>());
            inDegree.put(id, 0);
        }

        // Include scheduled dependency edges if t_etl_schedule_dependency exists
        try {
            List<Map<String, Object>> deps = jdbcTemplate.queryForList(
                    "SELECT dep.upstream_schedule_id, dep.downstream_schedule_id, "
                            + "u.flow_id AS source_flow_id, d.flow_id AS target_flow_id "
                            + "FROM t_etl_schedule_dependency dep "
                            + "JOIN t_etl_schedule u ON dep.upstream_schedule_id = u.id "
                            + "JOIN t_etl_schedule d ON dep.downstream_schedule_id = d.id"
            );
            for (Map<String, Object> dep : deps) {
                String sourceFlow = String.valueOf(val(dep, "source_flow_id"));
                String targetFlow = String.valueOf(val(dep, "target_flow_id"));
                String srcNode = "flow-" + sourceFlow;
                String dstNode = "flow-" + targetFlow;
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("id", "dep-" + val(dep, "upstream_schedule_id") + "-" + val(dep, "downstream_schedule_id"));
                edge.put("source", srcNode);
                edge.put("target", dstNode);
                edge.put("upstreamScheduleId", String.valueOf(val(dep, "upstream_schedule_id")));
                edge.put("downstreamScheduleId", String.valueOf(val(dep, "downstream_schedule_id")));
                edge.put("label", "ON_SUCCESS");
                edges.add(edge);
                if (nodeById.containsKey(srcNode) && nodeById.containsKey(dstNode) && !srcNode.equals(dstNode)) {
                    adjacency.get(srcNode).add(dstNode);
                    inDegree.put(dstNode, inDegree.get(dstNode) + 1);
                }
            }
        } catch (Exception ignored) {
            // table may not exist in older schemas
        }

        // Kahn topological layering
        Map<String, Integer> layers = new LinkedHashMap<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
                layers.put(entry.getKey(), 0);
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            int currentLayer = layers.containsKey(current) ? layers.get(current) : 0;
            List<String> children = adjacency.get(current);
            if (children != null) {
                for (String child : children) {
                    int nextLayer = Math.max(layers.containsKey(child) ? layers.get(child) : 0, currentLayer + 1);
                    layers.put(child, nextLayer);
                    int rem = inDegree.get(child) - 1;
                    inDegree.put(child, rem);
                    if (rem == 0) {
                        queue.add(child);
                    }
                }
            }
        }
        Map<Integer, Integer> rowCounters = new LinkedHashMap<>();
        for (Map<String, Object> node : nodes) {
            String id = String.valueOf(node.get("id"));
            int layer = layers.containsKey(id) ? layers.get(id) : 0;
            int row = rowCounters.containsKey(layer) ? rowCounters.get(layer) : 0;
            rowCounters.put(layer, row + 1);
            node.put("layer", layer);
            Map<String, Object> pos = new LinkedHashMap<>();
            pos.put("x", layer * 280 + 40);
            pos.put("y", row * 140 + 40);
            node.put("position", pos);
        }

        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        graph.put("layout", "KAHN_TOPOLOGICAL");
        return graph;
    }

    /**
     * R6-B2 (REQ-05): Time-bucketed throughput and failure-rate trend aggregation.
     */
    public Map<String, Object> getTimeseriesTrends(String range, String bucket) {
        String r = range == null ? "24h" : range.trim().toLowerCase(Locale.ROOT);
        String b = bucket == null ? "1h" : bucket.trim().toLowerCase(Locale.ROOT);
        long windowSeconds;
        if ("24h".equals(r)) {
            windowSeconds = 24L * 3600L;
        } else if ("7d".equals(r)) {
            windowSeconds = 7L * 24L * 3600L;
        } else {
            throw new IllegalArgumentException("INVALID_TIME_RANGE: " + range);
        }
        long bucketSeconds = "1d".equals(b) ? 86400L : 3600L;
        int bucketCount = (int) Math.max(1L, windowSeconds / bucketSeconds);
        Instant now = Instant.now();
        long startEpoch = now.getEpochSecond() - windowSeconds;
        Timestamp windowStart = Timestamp.from(Instant.ofEpochSecond(startEpoch));
        Timestamp windowEnd = Timestamp.from(now);

        List<Map<String, Object>> buckets = new ArrayList<>(bucketCount);
        DoubleSummaryStatistics[] throughput = new DoubleSummaryStatistics[bucketCount];
        for (int i = 0; i < bucketCount; i++) {
            long ts = startEpoch + i * bucketSeconds;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ts", Instant.ofEpochSecond(ts).toString());
            item.put("succeeded", 0L);
            item.put("failed", 0L);
            item.put("rowsRead", 0L);
            item.put("rowsWritten", 0L);
            throughput[i] = new DoubleSummaryStatistics();
            buckets.add(item);
        }

        List<Map<String, Object>> slowNodes = new ArrayList<>();
        try {
            jdbcTemplate.query(
                    "SELECT r.id, r.status, r.start_time, r.end_time, res.summary_json "
                            + "FROM t_etl_run r LEFT JOIN t_etl_run_result res ON res.id = r.id "
                            + "WHERE r.start_time BETWEEN ? AND ? ORDER BY r.start_time DESC, r.id", row -> {
                Instant started = row.getTimestamp("start_time").toInstant();
                int idx = (int) Math.min(bucketCount - 1, Math.max(0, (started.getEpochSecond() - startEpoch) / bucketSeconds));
                Map<String, Object> bucketMap = buckets.get(idx);
                String status = row.getString("status");
                if ("SUCCEEDED".equalsIgnoreCase(status)) {
                    bucketMap.put("succeeded", ((Number) bucketMap.get("succeeded")).longValue() + 1L);
                } else if ("FAILED".equalsIgnoreCase(status)) {
                    bucketMap.put("failed", ((Number) bucketMap.get("failed")).longValue() + 1L);
                }
                long rRead = 0L;
                long rWrite = 0L;
                boolean observedWrites = false;
                String summary = row.getString("summary_json");
                if (summary != null) {
                    try {
                        JsonNode sNode = SUMMARY_MAPPER.readTree(summary);
                        rRead = sNode.path("rowsRead").asLong(sNode.path("readRows").asLong(0L));
                        long written = sNode.path("rowsWritten").asLong(
                                sNode.path("writtenRows").asLong(sNode.path("batchedRows").asLong(-1L)));
                        observedWrites = written >= 0L;
                        rWrite = Math.max(0L, written);
                    } catch (IOException ignoredSummary) {
                        // ignore malformed summary JSON
                    }
                }
                bucketMap.put("rowsRead", ((Number) bucketMap.get("rowsRead")).longValue() + rRead);
                bucketMap.put("rowsWritten", ((Number) bucketMap.get("rowsWritten")).longValue() + rWrite);
                Timestamp finished = row.getTimestamp("end_time");
                if (finished == null || finished.toInstant().isBefore(started)) {
                    return;
                }
                long durationMs = Duration.between(started, finished.toInstant()).toMillis();
                // Only indistinguishable timestamps need the historical one-second denominator.
                if (observedWrites) {
                    double seconds = durationMs == 0L ? 1.0d : durationMs / 1000.0d;
                    throughput[idx].accept(rWrite / seconds);
                }

                if (slowNodes.size() < SLOW_NODE_LIMIT
                        || durationMs > toLong(slowNodes.get(SLOW_NODE_LIMIT - 1).get("durationMs"))) {
                    Map<String, Object> slow = new LinkedHashMap<>();
                    String rid = row.getString("id");
                    slow.put("runId", rid);
                    slow.put("nodeId", "run:" + rid);
                    slow.put("status", status);
                    slow.put("durationSeconds", durationMs / 1000L);
                    slow.put("durationMs", durationMs);
                    slow.put("rowsRead", rRead);
                    slow.put("rowsWritten", rWrite);
                    slowNodes.add(slow);
                    slowNodes.sort((left, right) -> Long.compare(
                            toLong(right.get("durationMs")), toLong(left.get("durationMs"))));
                    if (slowNodes.size() > SLOW_NODE_LIMIT) {
                        slowNodes.remove(SLOW_NODE_LIMIT);
                    }
                }
            }, windowStart, windowEnd);
        } catch (BadSqlGrammarException missingTable) {
            // t_etl_run may not exist in lightweight unit-test H2 contexts
        }
        for (int i = 0; i < bucketCount; i++) {
            buckets.get(i).put("avgThroughputRps", throughput[i].getAverage());
            buckets.get(i).put("throughputSampleCount", throughput[i].getCount());
        }

        try {
            List<Map<String, Object>> metricRows = jdbcTemplate.queryForList(
                    "SELECT run_id, node_id, rows_in, rows_out, duration_ms FROM t_etl_node_metric "
                            + "WHERE created_at BETWEEN ? AND ? ORDER BY duration_ms DESC, id DESC LIMIT ?",
                    windowStart, windowEnd, SLOW_NODE_LIMIT);
            if (!metricRows.isEmpty()) {
                slowNodes.clear();
                for (Map<String, Object> m : metricRows) {
                    Map<String, Object> slow = new LinkedHashMap<>();
                    slow.put("runId", String.valueOf(val(m, "run_id")));
                    slow.put("nodeId", String.valueOf(val(m, "node_id")));
                    slow.put("durationMs", toLong(val(m, "duration_ms")));
                    slow.put("durationSeconds", Math.max(0L, toLong(val(m, "duration_ms")) / 1000L));
                    slow.put("rowsRead", toLong(val(m, "rows_in")));
                    slow.put("rowsWritten", toLong(val(m, "rows_out")));
                    slow.put("status", "RECORDED");
                    slowNodes.add(slow);
                }
            }
        } catch (BadSqlGrammarException missingTable) {
            // fallback to t_etl_run duration top-10 already populated
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("range", r);
        result.put("bucket", b);
        result.put("buckets", buckets);
        result.put("slowNodes", slowNodes);
        return result;
    }

    private static long toLong(Object raw) {
        if (raw instanceof Number) return ((Number) raw).longValue();
        if (raw == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static Object val(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        return row.get(key.toUpperCase(Locale.ROOT));
    }

    private static String escapeLabel(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
