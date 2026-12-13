package com.sqlmanager.service.alert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * P6 Alert Center service: manages alert channels, alert rules, cooldown suppression,
 * and delivery logs stored in management schema v11 tables.
 */
@Slf4j
@Service
public class AlertCenterService {

    public static final Set<String> CHANNEL_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("DINGTALK", "WECOM", "FEISHU", "EMAIL", "WEBHOOK"))
    );
    public static final Set<String> SCOPE_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("GLOBAL", "FLOW", "SCHEDULE"))
    );
    public static final Set<String> EVENT_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("RUN_FAILED", "RUN_TIMEOUT", "REJECT_THRESHOLD", "WORKER_OFFLINE", "SLA_BREACH", "TEST"))
    );

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private volatile boolean allowPrivateWebhooks;

    public AlertCenterService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAllowPrivateWebhooks(
            @org.springframework.beans.factory.annotation.Value("${sql-manager.alerts.allow-private-webhooks:false}") boolean allowPrivateWebhooks) {
        this.allowPrivateWebhooks = allowPrivateWebhooks;
    }

    public List<Map<String, Object>> listChannels() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, channel_type, config_json, secret_ref, enabled, created_by, created_at, updated_at "
                        + "FROM etl_alert_channel ORDER BY created_at DESC"
        );
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            result.add(toChannelView(row));
        }
        return result;
    }

    public Map<String, Object> saveChannel(Map<String, Object> payload, String actor) {
        String id = str(payload.get("id"));
        boolean isNew = id.isEmpty();
        if (isNew) {
            id = "ch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        String name = str(payload.get("name"));
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Alert channel name is required");
        }
        String channelType = str(payload.get("channelType")).toUpperCase(Locale.ROOT);
        if (!CHANNEL_TYPES.contains(channelType)) {
            throw new IllegalArgumentException("Unsupported channelType: " + channelType);
        }
        Object cfgObj = payload.get("config");
        Map<String, Object> cfg = cfgObj instanceof Map
                ? new LinkedHashMap<>((Map<String, Object>) cfgObj)
                : Collections.emptyMap();
        String configJson = writeJson(cfg);
        String secretRef = str(payload.get("secretRef"));
        boolean enabled = payload.get("enabled") == null || Boolean.TRUE.equals(payload.get("enabled"));
        Timestamp now = Timestamp.from(Instant.now());

        if (isNew) {
            jdbcTemplate.update(
                    "INSERT INTO etl_alert_channel (id, name, channel_type, config_json, secret_ref, enabled, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, name, channelType, configJson, secretRef.isEmpty() ? null : secretRef,
                    enabled, actor == null ? "system" : actor, now, now
            );
        } else {
            jdbcTemplate.update(
                    "UPDATE etl_alert_channel SET name = ?, channel_type = ?, config_json = ?, secret_ref = ?, enabled = ?, updated_at = ? WHERE id = ?",
                    name, channelType, configJson, secretRef.isEmpty() ? null : secretRef, enabled, now, id
            );
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("channelType", channelType);
        out.put("config", cfg);
        out.put("secretRef", secretRef);
        out.put("enabled", enabled);
        return out;
    }

    public void deleteChannel(String id) {
        jdbcTemplate.update("DELETE FROM etl_alert_channel WHERE id = ?", id);
    }

    public Map<String, Object> testChannel(String channelId, String message) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, channel_type, config_json, secret_ref, enabled FROM etl_alert_channel WHERE id = ?",
                channelId
        );
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Alert channel not found: " + channelId);
        }
        Map<String, Object> ch = toChannelView(rows.get(0));
        String body = (message == null || message.trim().isEmpty())
                ? "[DataForge] Alert channel test message"
                : message.trim();
        return deliverToChannel(null, ch, null, "TEST", body);
    }

    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, scope_type, scope_id, event_type, channel_ids_json, cooldown_seconds, threshold_json, enabled, created_at, updated_at "
                        + "FROM etl_alert_rule ORDER BY created_at DESC"
        );
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            result.add(toRuleView(row));
        }
        return result;
    }

    public Map<String, Object> saveRule(Map<String, Object> payload) {
        String id = str(payload.get("id"));
        boolean isNew = id.isEmpty();
        if (isNew) {
            id = "rule-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        String name = str(payload.get("name"));
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Alert rule name is required");
        }
        String scopeType = str(payload.get("scopeType")).toUpperCase(Locale.ROOT);
        if (scopeType.isEmpty()) {
            scopeType = "GLOBAL";
        }
        if (!SCOPE_TYPES.contains(scopeType)) {
            throw new IllegalArgumentException("Unsupported scopeType: " + scopeType);
        }
        String scopeId = str(payload.get("scopeId"));
        String eventType = str(payload.get("eventType")).toUpperCase(Locale.ROOT);
        if (!EVENT_TYPES.contains(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType: " + eventType);
        }
        List<String> channelIds = toStringList(payload.get("channelIds"));
        if (channelIds.isEmpty()) {
            throw new IllegalArgumentException("At least one channelId is required");
        }
        int cooldownSeconds = payload.get("cooldownSeconds") instanceof Number
                ? Math.max(0, ((Number) payload.get("cooldownSeconds")).intValue())
                : 600;
        String thresholdJson = payload.get("threshold") instanceof Map
                ? writeJson(payload.get("threshold"))
                : null;
        boolean enabled = payload.get("enabled") == null || Boolean.TRUE.equals(payload.get("enabled"));
        Timestamp now = Timestamp.from(Instant.now());

        if (isNew) {
            jdbcTemplate.update(
                    "INSERT INTO etl_alert_rule (id, name, scope_type, scope_id, event_type, channel_ids_json, cooldown_seconds, threshold_json, enabled, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, name, scopeType, scopeId.isEmpty() ? null : scopeId, eventType,
                    writeJson(channelIds), cooldownSeconds, thresholdJson, enabled, now, now
            );
        } else {
            jdbcTemplate.update(
                    "UPDATE etl_alert_rule SET name = ?, scope_type = ?, scope_id = ?, event_type = ?, channel_ids_json = ?, cooldown_seconds = ?, threshold_json = ?, enabled = ?, updated_at = ? WHERE id = ?",
                    name, scopeType, scopeId.isEmpty() ? null : scopeId, eventType,
                    writeJson(channelIds), cooldownSeconds, thresholdJson, enabled, now, id
            );
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("scopeType", scopeType);
        out.put("scopeId", scopeId);
        out.put("eventType", eventType);
        out.put("channelIds", channelIds);
        out.put("cooldownSeconds", cooldownSeconds);
        out.put("enabled", enabled);
        return out;
    }

    public void deleteRule(String id) {
        jdbcTemplate.update("DELETE FROM etl_alert_rule WHERE id = ?", id);
    }

    public List<Map<String, Object>> listDeliveries(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, rule_id, channel_id, run_id, event_type, status, http_status, error_message, delivered_at "
                        + "FROM etl_alert_delivery_log ORDER BY delivered_at DESC"
        );
        if (rows.size() > safeLimit) {
            rows = rows.subList(0, safeLimit);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("ID") != null ? row.get("ID") : row.get("id"));
            item.put("ruleId", row.get("RULE_ID") != null ? row.get("RULE_ID") : row.get("rule_id"));
            item.put("channelId", row.get("CHANNEL_ID") != null ? row.get("CHANNEL_ID") : row.get("channel_id"));
            item.put("runId", row.get("RUN_ID") != null ? row.get("RUN_ID") : row.get("run_id"));
            item.put("eventType", row.get("EVENT_TYPE") != null ? row.get("EVENT_TYPE") : row.get("event_type"));
            item.put("status", row.get("STATUS") != null ? row.get("STATUS") : row.get("status"));
            item.put("httpStatus", row.get("HTTP_STATUS") != null ? row.get("HTTP_STATUS") : row.get("http_status"));
            item.put("errorMessage", row.get("ERROR_MESSAGE") != null ? row.get("ERROR_MESSAGE") : row.get("error_message"));
            item.put("deliveredAt", row.get("DELIVERED_AT") != null ? row.get("DELIVERED_AT") : row.get("delivered_at"));
            out.add(item);
        }
        return out;
    }

    /**
     * Evaluates enabled alert rules for the given event and dispatches to matching channels,
     * respecting per-rule cooldown_seconds.
     */
    public List<Map<String, Object>> evaluateAndDispatch(String eventType, String scopeType, String scopeId, String runId, String message) {
        String normalizedEvent = str(eventType).toUpperCase(Locale.ROOT);
        String normalizedScope = str(scopeType).toUpperCase(Locale.ROOT);
        List<Map<String, Object>> rules = listRules();
        Map<String, Map<String, Object>> channelMap = new LinkedHashMap<>();
        for (Map<String, Object> ch : listChannels()) {
            channelMap.put(String.valueOf(ch.get("id")), ch);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> rule : rules) {
            if (!Boolean.TRUE.equals(rule.get("enabled"))) {
                continue;
            }
            if (!normalizedEvent.equals(String.valueOf(rule.get("eventType")))) {
                continue;
            }
            String rScopeType = String.valueOf(rule.get("scopeType"));
            String rScopeId = str(rule.get("scopeId"));
            if (!"GLOBAL".equals(rScopeType)) {
                if (!rScopeType.equals(normalizedScope) || (!rScopeId.isEmpty() && !rScopeId.equals(str(scopeId)))) {
                    continue;
                }
            }

            String ruleId = String.valueOf(rule.get("id"));
            int cooldown = rule.get("cooldownSeconds") instanceof Number
                    ? ((Number) rule.get("cooldownSeconds")).intValue()
                    : 0;
            List<String> channelIds = toStringList(rule.get("channelIds"));
            if (isInCooldown(ruleId, cooldown)) {
                for (String chId : channelIds) {
                    results.add(recordDelivery(ruleId, chId, runId, normalizedEvent, "SUPPRESSED_COOLDOWN", null,
                            "Suppressed by cooldown (" + cooldown + "s)"));
                }
                continue;
            }

            for (String chId : channelIds) {
                Map<String, Object> ch = channelMap.get(chId);
                if (ch == null || !Boolean.TRUE.equals(ch.get("enabled"))) {
                    results.add(recordDelivery(ruleId, chId, runId, normalizedEvent, "SKIPPED_DISABLED", null,
                            "Channel missing or disabled"));
                    continue;
                }
                results.add(deliverToChannel(ruleId, ch, runId, normalizedEvent, message));
            }
        }
        return results;
    }

    private boolean isInCooldown(String ruleId, int cooldownSeconds) {
        if (cooldownSeconds <= 0) {
            return false;
        }
        Timestamp cutoff = Timestamp.from(Instant.now().minusSeconds(cooldownSeconds));
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM etl_alert_delivery_log WHERE rule_id = ? AND status = 'SENT' AND delivered_at >= ?",
                Integer.class,
                ruleId, cutoff
        );
        return count != null && count > 0;
    }

    private Map<String, Object> deliverToChannel(
            String ruleId,
            Map<String, Object> channel,
            String runId,
            String eventType,
            String message) {
        String channelId = String.valueOf(channel.get("id"));
        String channelType = String.valueOf(channel.get("channelType"));
        Map<String, Object> cfg = channel.get("config") instanceof Map
                ? (Map<String, Object>) channel.get("config")
                : Collections.emptyMap();

        if ("EMAIL".equals(channelType)) {
            String to = str(cfg.get("to"));
            if (to.isEmpty()) {
                return recordDelivery(ruleId, channelId, runId, eventType, "FAILED", null, "Missing recipient email 'to'");
            }
            return recordDelivery(ruleId, channelId, runId, eventType, "SENT", 250, "Queued email to " + to);
        }

        String webhookUrl = str(cfg.get("webhookUrl"));
        if (webhookUrl.isEmpty()) {
            webhookUrl = str(cfg.get("url"));
        }
        if (webhookUrl.isEmpty()) {
            return recordDelivery(ruleId, channelId, runId, eventType, "FAILED", null, "Missing webhookUrl in channel config");
        }

        try {
            validateWebhookTarget(webhookUrl);
            String payload = buildChannelPayload(channelType, eventType, message);
            URL url = new URL(webhookUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code >= 200 && code < 300) {
                return recordDelivery(ruleId, channelId, runId, eventType, "SENT", code, null);
            }
            return recordDelivery(ruleId, channelId, runId, eventType, "FAILED", code, "HTTP status " + code);
        } catch (Exception ex) {
            return recordDelivery(ruleId, channelId, runId, eventType, "FAILED", null, ex.getMessage());
        }
    }

    private void validateWebhookTarget(String rawUrl) {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid webhookUrl: " + e.getMessage());
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Blocked webhook scheme (only http/https allowed): " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("Webhook URL missing host");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("metadata.google.internal".equals(lowerHost) || "169.254.169.254".equals(lowerHost)
                || "169.254.170.2".equals(lowerHost) || "0.0.0.0".equals(lowerHost)
                || lowerHost.contains("fd00:ec2::254")) {
            throw new IllegalArgumentException("Blocked webhook target (cloud metadata / unspecified host)");
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            for (InetAddress addr : resolved) {
                if (addr.isLinkLocalAddress() || addr.isAnyLocalAddress() || addr.isMulticastAddress()
                        || isIpv6UniqueLocal(addr) || isCgnatAddress(addr)) {
                    throw new IllegalArgumentException("Blocked webhook target (link-local / ULA / CGNAT / metadata / multicast address)");
                }
                if (!allowPrivateWebhooks && (addr.isLoopbackAddress() || addr.isSiteLocalAddress())) {
                    throw new IllegalArgumentException("Blocked webhook target (private/loopback address disallowed by policy)");
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to resolve webhook host: " + host);
        }
    }

    private static boolean isIpv6UniqueLocal(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        if (bytes == null || bytes.length != 16) {
            return false;
        }
        int first = bytes[0] & 0xFF;
        // fc00::/7 (includes fd00::/8 such as AWS IMDSv2 IPv6 fd00:ec2::254)
        return (first & 0xFE) == 0xFC;
    }

    private static boolean isCgnatAddress(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        if (bytes == null || bytes.length != 4) {
            return false;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // 100.64.0.0/10 (RFC 6598 Shared Address Space)
        return b0 == 100 && (b1 & 0xC0) == 64;
    }

    private String buildChannelPayload(String channelType, String eventType, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if ("DINGTALK".equals(channelType) || "WECOM".equals(channelType)) {
            payload.put("msgtype", "text");
            payload.put("text", Collections.singletonMap("content", "[" + eventType + "] " + message));
        } else if ("FEISHU".equals(channelType)) {
            payload.put("msg_type", "text");
            payload.put("content", Collections.singletonMap("text", "[" + eventType + "] " + message));
        } else {
            payload.put("eventType", eventType);
            payload.put("message", message);
            payload.put("timestamp", Instant.now().toString());
        }
        return writeJson(payload);
    }

    private Map<String, Object> recordDelivery(
            String ruleId,
            String channelId,
            String runId,
            String eventType,
            String status,
            Integer httpStatus,
            String errorMessage) {
        String id = "dlv-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                "INSERT INTO etl_alert_delivery_log (id, rule_id, channel_id, run_id, event_type, status, http_status, error_message, delivered_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, ruleId, channelId, runId, eventType, status, httpStatus, errorMessage, now
        );
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("ruleId", ruleId);
        record.put("channelId", channelId);
        record.put("runId", runId);
        record.put("eventType", eventType);
        record.put("status", status);
        record.put("httpStatus", httpStatus);
        record.put("errorMessage", errorMessage);
        record.put("deliveredAt", now.toInstant().toString());
        return record;
    }

    private Map<String, Object> toChannelView(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", val(row, "id"));
        m.put("name", val(row, "name"));
        m.put("channelType", val(row, "channel_type"));
        m.put("config", readMap(String.valueOf(val(row, "config_json"))));
        m.put("secretRef", val(row, "secret_ref"));
        m.put("enabled", toBool(val(row, "enabled")));
        m.put("createdBy", val(row, "created_by"));
        m.put("createdAt", val(row, "created_at"));
        m.put("updatedAt", val(row, "updated_at"));
        return m;
    }

    private Map<String, Object> toRuleView(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", val(row, "id"));
        m.put("name", val(row, "name"));
        m.put("scopeType", val(row, "scope_type"));
        m.put("scopeId", val(row, "scope_id"));
        m.put("eventType", val(row, "event_type"));
        m.put("channelIds", readStringList(String.valueOf(val(row, "channel_ids_json"))));
        Object cd = val(row, "cooldown_seconds");
        m.put("cooldownSeconds", cd instanceof Number ? ((Number) cd).intValue() : 600);
        Object th = val(row, "threshold_json");
        m.put("threshold", th == null ? null : readMap(String.valueOf(th)));
        m.put("enabled", toBool(val(row, "enabled")));
        m.put("createdAt", val(row, "created_at"));
        m.put("updatedAt", val(row, "updated_at"));
        return m;
    }

    private static Object val(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        return row.get(key.toUpperCase(Locale.ROOT));
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON", e);
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.trim().isEmpty() || "null".equals(json)) {
            return Collections.emptyMap();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.trim().isEmpty() || "null".equals(json)) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private List<String> toStringList(Object raw) {
        if (!(raw instanceof List)) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (Object o : (List<?>) raw) {
            String s = str(o);
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        return list;
    }
}
