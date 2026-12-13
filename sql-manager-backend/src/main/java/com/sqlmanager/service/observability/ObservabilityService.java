package com.sqlmanager.service.observability;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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

        // Replay existing buffered events for late joiners
        List<Map<String, Object>> history = getRunLogs(runId);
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
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("runId", runId);
        evt.put("level", level == null ? "INFO" : level.toUpperCase(Locale.ROOT));
        evt.put("nodeId", nodeId == null ? "" : nodeId);
        evt.put("message", redactSecrets(message == null ? "" : message));
        evt.put("timestamp", Instant.now().toString());

        List<Map<String, Object>> buf;
        synchronized (runLogBuffers) {
            buf = runLogBuffers.get(runId);
            if (buf == null) {
                buf = Collections.synchronizedList(new ArrayList<>());
                runLogBuffers.put(runId, buf);
            }
        }
        synchronized (buf) {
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

    public List<Map<String, Object>> getRunLogs(String runId) {
        List<Map<String, Object>> buf;
        synchronized (runLogBuffers) {
            buf = runLogBuffers.get(runId);
        }
        if (buf == null) {
            return Collections.emptyList();
        }
        synchronized (buf) {
            return new ArrayList<>(buf);
        }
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
     * Builds cross-job schedule DAG (nodes + dependency edges) for Vue Flow visualization.
     */
    public Map<String, Object> getScheduleDag() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        try {
            List<Map<String, Object>> flows = jdbcTemplate.queryForList(
                    "SELECT id, name, description, revision FROM t_etl_flow ORDER BY id ASC"
            );
            int idx = 0;
            for (Map<String, Object> flow : flows) {
                String flowId = String.valueOf(val(flow, "id"));
                String name = String.valueOf(val(flow, "name"));
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("id", "flow-" + flowId);
                node.put("flowId", flowId);
                node.put("label", name);
                node.put("revision", val(flow, "revision"));
                Map<String, Object> pos = new LinkedHashMap<>();
                pos.put("x", (idx % 4) * 260 + 40);
                pos.put("y", (idx / 4) * 140 + 40);
                node.put("position", pos);
                nodes.add(node);
                idx++;
            }
        } catch (Exception ignored) {
            // empty
        }

        // Include scheduled dependency edges if t_etl_schedule_dependency exists
        try {
            List<Map<String, Object>> deps = jdbcTemplate.queryForList(
                    "SELECT u.flow_id AS source_flow_id, d.flow_id AS target_flow_id "
                            + "FROM t_etl_schedule_dependency dep "
                            + "JOIN t_etl_schedule u ON dep.upstream_schedule_id = u.id "
                            + "JOIN t_etl_schedule d ON dep.downstream_schedule_id = d.id"
            );
            for (Map<String, Object> dep : deps) {
                String sourceFlow = String.valueOf(val(dep, "source_flow_id"));
                String targetFlow = String.valueOf(val(dep, "target_flow_id"));
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("id", "dep-" + sourceFlow + "-" + targetFlow);
                edge.put("source", "flow-" + sourceFlow);
                edge.put("target", "flow-" + targetFlow);
                edge.put("label", "ON_SUCCESS");
                edges.add(edge);
            }
        } catch (Exception ignored) {
            // table may not exist in older schemas
        }

        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        return graph;
    }

    private static Object val(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        return row.get(key.toUpperCase(Locale.ROOT));
    }

    private static String escapeLabel(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
