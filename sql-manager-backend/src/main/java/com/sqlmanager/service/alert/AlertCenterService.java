package com.sqlmanager.service.alert;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.service.ProjectAccessService;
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
    private com.sqlmanager.service.SecretService secretService;
    private ProjectAccessService projectAccessService;

    public AlertCenterService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectAccessService(ProjectAccessService access) { this.projectAccessService = access; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecretService(com.sqlmanager.service.SecretService secretService) {
        this.secretService = secretService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAllowPrivateWebhooks(
            @org.springframework.beans.factory.annotation.Value("${sql-manager.alerts.allow-private-webhooks:false}") boolean allowPrivateWebhooks) {
        this.allowPrivateWebhooks = allowPrivateWebhooks;
    }

    public List<Map<String, Object>> listChannels() {
        return listChannelsInternal(true);
    }

    private List<Map<String, Object>> listChannelsInternal(boolean redact) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, channel_type, config_json, secret_ref, enabled, created_by, created_at, updated_at "
                        + "FROM etl_alert_channel ORDER BY created_at DESC"
        );
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            result.add(toChannelView(row, redact));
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
        return deliverToChannel(null, ch, null, "TEST", body, null);
    }

    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, scope_type, scope_id, event_type, channel_ids_json, cooldown_seconds, threshold_json, enabled, created_at, updated_at "
                        + "FROM etl_alert_rule ORDER BY created_at DESC");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) result.add(toRuleView(row));
        return result;
    }

    public List<Map<String, Object>> listRules(long actorId, String role, ProjectAccessService access) {
        if (access == null) throw new com.sqlmanager.common.security.ProjectAccessException(503,"acl.unavailable","Project ACL service unavailable");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, scope_type, scope_id, event_type, channel_ids_json, cooldown_seconds, threshold_json, enabled, created_at, updated_at "
                        + "FROM etl_alert_rule ORDER BY created_at DESC"
        );
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String scopeType = String.valueOf(row.get("scope_type") != null ? row.get("scope_type") : row.get("SCOPE_TYPE"));
            Object rawScopeId = row.get("scope_id") != null ? row.get("scope_id") : row.get("SCOPE_ID");
            if (actorId > 0) {
                if ("GLOBAL".equalsIgnoreCase(scopeType)) {
                    access.requireAdmin(role);
                } else {
                    String raw = rawScopeId == null ? null : String.valueOf(rawScopeId);
                    List<Long> projects = "FLOW".equalsIgnoreCase(scopeType)
                            ? jdbcTemplate.queryForList("SELECT project_id FROM t_etl_flow_project WHERE flow_id=?", Long.class, raw)
                            : "SCHEDULE".equalsIgnoreCase(scopeType)
                            ? jdbcTemplate.queryForList("SELECT fp.project_id FROM t_etl_schedule s JOIN t_etl_flow_project fp ON fp.flow_id=s.flow_id WHERE s.id=?", Long.class, raw)
                            : Collections.emptyList();
                    if (projects.isEmpty()) throw com.sqlmanager.common.security.ProjectAccessException.notFound();
                    boolean readable = false;
                    for (Long project : projects) {
                        try { access.requireRead(project, actorId, role); readable = true; break; }
                        catch (com.sqlmanager.common.security.ProjectAccessException denied) { /* try next referenced project */ }
                    }
                    if (!readable) throw com.sqlmanager.common.security.ProjectAccessException.notFound();
                }
            }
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
        if (!"GLOBAL".equals(scopeType) && (scopeId.isEmpty() || scopeId.length() > 64)) {
            throw new IllegalArgumentException("A scopeId is required for " + scopeType);
        }
        if ("GLOBAL".equals(scopeType)) scopeId = "";
        TerminalAlertPolicy.validate(eventType, payload.get("threshold"));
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
        out.put("threshold", payload.get("threshold"));
        out.put("thresholdValid", true);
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
                        + "FROM etl_alert_delivery_log ORDER BY delivered_at DESC, id DESC LIMIT ?", safeLimit
        );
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
            TerminalReceipt.describe(item);
            out.add(item);
        }
        return out;
    }

    /**
     * Evaluates enabled alert rules for the given event and dispatches to matching channels,
     * respecting per-rule cooldown_seconds.
     */
    public synchronized List<Map<String, Object>> evaluateAndDispatch(String eventType, String scopeType, String scopeId, String runId, String message) {
        String normalizedEvent = str(eventType).toUpperCase(Locale.ROOT);
        // This compatibility entry point has no trusted numeric observation.
        if (TerminalAlertPolicy.metric(normalizedEvent) != null) return Collections.emptyList();
        String normalizedScope = str(scopeType).toUpperCase(Locale.ROOT);
        List<Map<String, Object>> rules = listRules();
        Map<String, Map<String, Object>> channelMap = new LinkedHashMap<>();
        for (Map<String, Object> ch : listChannelsInternal(false)) {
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
                if (!rScopeType.equals(normalizedScope) || rScopeId.isEmpty() || !rScopeId.equals(str(scopeId))) {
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
                results.add(deliverToChannel(ruleId, ch, runId, normalizedEvent, message, null));
            }
        }
        return results;
    }

    @FunctionalInterface
    public interface TerminalTarget {
        void accept(String event, String ruleId, String channelId);
    }

    /** One pass over the union of global, flow and trusted schedule scopes. */
    public void forEachTerminalTarget(Map<String, Object> facts, TerminalTarget target) {
        for (Map<String, Object> rule : listRules()) {
            if (!TerminalAlertPolicy.matches(rule, facts)) continue;
            for (String channel : toStringList(rule.get("channelIds"))) {
                target.accept(str(rule.get("eventType")), str(rule.get("id")), channel);
            }
        }
    }

    /** Recover a committed receipt after a process stop between logging and acknowledging the intent. */
    public String terminalReceipt(String key, long generation) {
        TerminalReceipt receipt = new TerminalReceipt(key, generation, 0);
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM etl_alert_delivery_log WHERE id LIKE ? AND status <> 'FAILED' LIMIT 1",
                String.class, receipt.prefix() + "%");
        return statuses.isEmpty() ? null : statuses.get(0);
    }

    /**
     * The supported deployment has a single Alert Center. Serialize the rule cooldown decision through
     * the first durable receipt, without holding a JDBC transaction open across a network operation.
     */
    public synchronized String dispatchTerminal(Map<String, Object> facts, String event, String ruleId,
                                                 String channelId, String key, int attempt) {
        long generation = ((Number) facts.get("executionGeneration")).longValue();
        String recorded = terminalReceipt(key, generation);
        if (recorded != null) return recorded;
        TerminalReceipt receipt = new TerminalReceipt(key, generation, attempt);
        String runId = str(facts.get("id"));
        List<Map<String, Object>> rules = jdbcTemplate.queryForList(
                "SELECT * FROM etl_alert_rule WHERE id = ?", ruleId);
        Map<String, Object> rule = rules.isEmpty() ? Collections.emptyMap() : toRuleView(rules.get(0));
        if (!event.equals(rule.get("eventType")) || !toStringList(rule.get("channelIds")).contains(channelId)
                || !TerminalAlertPolicy.matches(rule, facts)) {
            recordDelivery(receipt, ruleId, channelId, runId, event, "SKIPPED_DISABLED", null, "Rule no longer matches");
            return "SKIPPED_DISABLED";
        }
        int cooldown = ((Number) rule.get("cooldownSeconds")).intValue();
        if (cooldown > 0 && suppressed(receipt, ruleId, runId, event, cooldown)) {
            recordDelivery(receipt, ruleId, channelId, runId, event, "SUPPRESSED_COOLDOWN", null, "Suppressed by cooldown");
            return "SUPPRESSED_COOLDOWN";
        }
        List<Map<String, Object>> channels = jdbcTemplate.queryForList(
                "SELECT * FROM etl_alert_channel WHERE id = ?", channelId);
        if (channels.isEmpty() || !toBool(val(channels.get(0), "enabled"))) {
            recordDelivery(receipt, ruleId, channelId, runId, event, "SKIPPED_DISABLED", null, "Channel missing or disabled");
            return "SKIPPED_DISABLED";
        }
        String body = "ETL run=" + runId + " generation=" + generation + " flow=" + facts.get("flowId")
                + (facts.get("scheduleId") == null ? "" : " schedule=" + facts.get("scheduleId"))
                + " status=" + facts.get("status") + " rule=" + ruleId + " delivery=" + key;
        String metric = TerminalAlertPolicy.metric(event);
        if (metric != null) body += " " + metric + "=" + facts.get(metric);
        Map<String, Object> result = deliverToChannel(ruleId, toChannelView(channels.get(0)), runId, event, body, receipt);
        return str(result.get("status"));
    }

    private boolean suppressed(TerminalReceipt receipt, String ruleId, String runId, String event, int cooldown) {
        // The decision is per rule and run generation, not per channel. A failed first delivery
        // must not be suppressed on retry by its successful sibling or a later notification.
        List<String> group = jdbcTemplate.queryForList("SELECT status FROM etl_alert_delivery_log"
                        + " WHERE rule_id=? AND run_id=? AND event_type=? AND id LIKE ? LIMIT 1",
                String.class, ruleId, runId, event, receipt.sameGenerationPattern());
        return group.isEmpty() ? isInCooldown(ruleId, cooldown) : "SUPPRESSED_COOLDOWN".equals(group.get(0));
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
            String message, TerminalReceipt receipt) {
        String channelId = String.valueOf(channel.get("id"));
        String channelType = String.valueOf(channel.get("channelType"));
        Map<String, Object> cfg = channel.get("config") instanceof Map
                ? (Map<String, Object>) channel.get("config")
                : Collections.emptyMap();

        if ("EMAIL".equals(channelType)) {
            String to = str(cfg.get("to"));
            if (to.isEmpty()) {
                return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", null, "Missing recipient email 'to'");
            }
            String smtpHost = str(cfg.get("smtpHost"));
            if (smtpHost.isEmpty()) {
                return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", null, "Missing smtpHost in EMAIL channel config");
            }
            int smtpPort = 587;
            if (cfg.get("smtpPort") instanceof Number) {
                smtpPort = ((Number) cfg.get("smtpPort")).intValue();
            } else if (cfg.get("smtpPort") != null && !str(cfg.get("smtpPort")).isEmpty()) {
                try {
                    smtpPort = Integer.parseInt(String.valueOf(cfg.get("smtpPort")).trim());
                } catch (NumberFormatException ignored) {
                    smtpPort = 587;
                }
            }
            String from = str(cfg.get("from"));
            if (from.isEmpty()) {
                from = "noreply@dataforge.local";
            }
            boolean useSsl = smtpPort == 465 || Boolean.TRUE.equals(cfg.get("ssl")) || "true".equalsIgnoreCase(str(cfg.get("ssl")));
            boolean useStartTls = !useSsl && (Boolean.TRUE.equals(cfg.get("starttls")) || "true".equalsIgnoreCase(str(cfg.get("starttls"))));
            String smtpUser = str(cfg.get("smtpUser"));
            if (smtpUser.isEmpty()) {
                smtpUser = str(cfg.get("username"));
            }
            try {
                validateSmtpHost(smtpHost);
                String smtpPassword = resolveChannelSecret(channel, cfg);
                if (smtpUser.isEmpty() && !smtpPassword.isEmpty()) {
                    smtpUser = from;
                }
                int smtpCode = sendSmtpEmail(smtpHost, smtpPort, from, to, "[DataForge] " + eventType, message,
                        smtpUser, smtpPassword, useSsl, useStartTls);
                if (smtpCode >= 200 && smtpCode < 300) {
                    return recordDelivery(receipt, ruleId, channelId, runId, eventType, "SENT", smtpCode, "Delivered to " + to);
                }
                return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", smtpCode, "SMTP status " + smtpCode);
            } catch (org.springframework.dao.DataAccessException failure) {
                throw failure;
            } catch (Exception ex) {
                return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", null, redactError(ex.getMessage()));
            }
        }

        String webhookUrl = str(cfg.get("webhookUrl"));
        if (webhookUrl.isEmpty()) {
            webhookUrl = str(cfg.get("url"));
        }
        if (webhookUrl.isEmpty()) {
            return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", null, "Missing webhookUrl in channel config");
        }

        try {
            validateWebhookTarget(webhookUrl);
            String secret = resolveChannelSecret(channel, cfg);
            long timestampMs = System.currentTimeMillis();
            String effectiveUrl = webhookUrl;
            String payload = buildChannelPayload(channelType, eventType, message);
            String signatureHeader = null;
            if (!secret.isEmpty()) {
                if ("DINGTALK".equals(channelType)) {
                    String sign = computeDingTalkSign(timestampMs, secret);
                    String sep = effectiveUrl.contains("?") ? "&" : "?";
                    effectiveUrl = effectiveUrl + sep + "timestamp=" + timestampMs
                            + "&sign=" + java.net.URLEncoder.encode(sign, "UTF-8");
                } else if ("FEISHU".equals(channelType)) {
                    long tsSec = timestampMs / 1000L;
                    String sign = computeFeishuSign(tsSec, secret);
                    payload = injectFeishuSignature(payload, tsSec, sign);
                } else {
                    signatureHeader = "sha256=" + computeWebhookHmacHex(timestampMs, payload, secret);
                }
            }
            URL url = new URL(effectiveUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (receipt != null) conn.setRequestProperty("X-DataForge-Delivery-Id", receipt.key);
            if (signatureHeader != null) {
                conn.setRequestProperty("X-DataForge-Timestamp", String.valueOf(timestampMs));
                conn.setRequestProperty("X-DataForge-Signature-256", signatureHeader);
            }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code >= 200 && code < 300) {
                return recordDelivery(receipt, ruleId, channelId, runId, eventType, "SENT", code, null);
            }
            return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", code, "HTTP status " + code);
        } catch (org.springframework.dao.DataAccessException failure) {
            throw failure;
        } catch (Exception ex) {
            return recordDelivery(receipt, ruleId, channelId, runId, eventType, "FAILED", null, redactError(ex.getMessage()));
        }
    }

    public static String computeDingTalkSign(long timestampMs, String secret) throws Exception {
        String stringToSign = timestampMs + "\n" + secret;
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        return java.util.Base64.getEncoder().encodeToString(signData);
    }

    public static String computeFeishuSign(long timestampSec, String secret) throws Exception {
        String stringToSign = timestampSec + "\n" + secret;
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(new byte[0]);
        return java.util.Base64.getEncoder().encodeToString(signData);
    }

    public static String computeWebhookHmacHex(long timestampMs, String payload, String secret) throws Exception {
        String stringToSign = timestampMs + "." + (payload == null ? "" : payload);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String injectFeishuSignature(String payload, long tsSec, String sign) {
        if (payload != null && payload.startsWith("{")) {
            return "{\"timestamp\":\"" + tsSec + "\",\"sign\":\"" + sign + "\"," + payload.substring(1);
        }
        return payload;
    }

    private int sendSmtpEmail(String host, int port, String from, String to, String subject, String body) throws Exception {
        return sendSmtpEmail(host, port, from, to, subject, body, null, null, port == 465, port == 587);
    }

    int sendSmtpEmail(String host, int port, String from, String to, String subject, String body,
                      String username, String credential, boolean useSsl, boolean useStartTls) throws Exception {
        java.net.Socket rawSocket = new java.net.Socket();
        rawSocket.connect(new java.net.InetSocketAddress(host, port), 5000);
        rawSocket.setSoTimeout(8000);
        java.net.Socket activeSocket = rawSocket;
        if (useSsl) {
            javax.net.ssl.SSLSocketFactory sslFactory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            javax.net.ssl.SSLSocket sslSocket = (javax.net.ssl.SSLSocket) sslFactory.createSocket(rawSocket, host, port, true);
            sslSocket.startHandshake();
            activeSocket = sslSocket;
        }
        try (java.net.Socket socket = activeSocket) {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            java.io.BufferedWriter writer = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            assertSmtpCode(readSmtpCode(reader), 200, 299, "GREETING");
            assertSmtpCode(smtpCommand(writer, reader, "EHLO dataforge.local"), 200, 299, "EHLO");
            if (!useSsl && useStartTls) {
                assertSmtpCode(smtpCommand(writer, reader, "STARTTLS"), 200, 299, "STARTTLS");
                javax.net.ssl.SSLSocketFactory sslFactory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
                javax.net.ssl.SSLSocket tlsSocket = (javax.net.ssl.SSLSocket) sslFactory.createSocket(socket, host, port, true);
                tlsSocket.startHandshake();
                reader = new java.io.BufferedReader(new java.io.InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.UTF_8));
                writer = new java.io.BufferedWriter(new java.io.OutputStreamWriter(tlsSocket.getOutputStream(), StandardCharsets.UTF_8));
                assertSmtpCode(smtpCommand(writer, reader, "EHLO dataforge.local"), 200, 299, "EHLO(TLS)");
            }
            if (username != null && !username.isEmpty() && credential != null && !credential.isEmpty()) {
                String plainToken = java.util.Base64.getEncoder().encodeToString(
                        ("\0" + username + "\0" + credential).getBytes(StandardCharsets.UTF_8));
                assertSmtpCode(smtpCommand(writer, reader, "AUTH PLAIN " + plainToken), 200, 299, "AUTH PLAIN");
            }
            assertSmtpCode(smtpCommand(writer, reader, "MAIL FROM:<" + sanitizeSmtpAddr(from) + ">"), 200, 299, "MAIL FROM");
            assertSmtpCode(smtpCommand(writer, reader, "RCPT TO:<" + sanitizeSmtpAddr(to) + ">"), 200, 299, "RCPT TO");
            assertSmtpCode(smtpCommand(writer, reader, "DATA"), 300, 399, "DATA");
            writer.write("From: <" + sanitizeSmtpAddr(from) + ">\r\n");
            writer.write("To: <" + sanitizeSmtpAddr(to) + ">\r\n");
            writer.write("Subject: " + subject.replace("\r", " ").replace("\n", " ") + "\r\n");
            writer.write("Content-Type: text/plain; charset=UTF-8\r\n\r\n");
            writer.write((body == null ? "" : body).replace("\r\n.", "\r\n..") + "\r\n.\r\n");
            writer.flush();
            int dataCode = readSmtpCode(reader);
            assertSmtpCode(dataCode, 200, 299, "DATA_END");
            try {
                smtpCommand(writer, reader, "QUIT");
            } catch (Exception ignored) {
                // ignore QUIT close
            }
            return dataCode;
        }
    }

    private static void assertSmtpCode(int code, int minOk, int maxOk, String stage) throws java.io.IOException {
        if (code < minOk || code > maxOk) {
            throw new java.io.IOException("SMTP " + stage + " rejected with code " + code);
        }
    }

    private static String redactError(String msg) {
        if (msg == null) {
            return null;
        }
        return msg.replaceAll("(?i)(auth\\s+plain\\s+)\\S+", "$1***")
                .replaceAll("(?i)(authorization[:=]\\s*|bearer\\s+|sign=)[^\\s,&]+", "$1***");
    }

    private static String sanitizeSmtpAddr(String addr) {
        return addr.replace("\r", "").replace("\n", "").replace("<", "").replace(">", "").trim();
    }

    private static int smtpCommand(java.io.BufferedWriter writer, java.io.BufferedReader reader, String cmd) throws Exception {
        writer.write(cmd + "\r\n");
        writer.flush();
        return readSmtpCode(reader);
    }

    private static int readSmtpCode(java.io.BufferedReader reader) throws Exception {
        String line;
        int code = 500;
        while ((line = reader.readLine()) != null) {
            if (line.length() >= 3) {
                code = Integer.parseInt(line.substring(0, 3));
            }
            if (line.length() < 4 || line.charAt(3) != '-') {
                break;
            }
        }
        return code;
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
        return recordDelivery(null, ruleId, channelId, runId, eventType, status, httpStatus, errorMessage);
    }

    private Map<String, Object> recordDelivery(TerminalReceipt receipt, String ruleId, String channelId,
                                                String runId, String eventType, String status, Integer httpStatus,
                                                String errorMessage) {
        String id = receipt == null ? "dlv-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : receipt.id();
        if (receipt != null && "FAILED".equals(status)) errorMessage = "Alert delivery failed";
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
        return toChannelView(row, false);
    }

    private Map<String, Object> toChannelView(Map<String, Object> row, boolean redact) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", val(row, "id"));
        m.put("name", val(row, "name"));
        m.put("channelType", val(row, "channel_type"));
        Map<String, Object> rawCfg = readMap(String.valueOf(val(row, "config_json")));
        if (redact) {
            Map<String, Object> safeCfg = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> entry : rawCfg.entrySet()) {
                String k = entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT);
                if (k.contains("secret") || k.contains("pass") || k.contains("token") || k.contains("credential")) {
                    safeCfg.put(entry.getKey(), "******");
                } else {
                    safeCfg.put(entry.getKey(), entry.getValue());
                }
            }
            m.put("config", safeCfg);
        } else {
            m.put("config", rawCfg);
        }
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
        m.put("thresholdValid", TerminalAlertPolicy.thresholdValid(str(m.get("eventType")), m.get("threshold")));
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

    private String resolveChannelSecret(Map<String, Object> channel, Map<String, Object> cfg) {
        String secretRef = str(channel.get("secretRef"));
        if (!secretRef.isEmpty()) {
            if (secretService == null) {
                throw new IllegalStateException("SecretService unavailable for alert channel secretRef");
            }
            com.sqlmanager.service.SecretService.ResolvedSecret resolved = secretService.resolveReference(secretRef);
            return resolved == null || resolved.plaintext == null ? "" : resolved.plaintext;
        }
        String secret = str(cfg.get("signingSecret"));
        if (secret.isEmpty()) {
            secret = str(cfg.get("secret"));
        }
        return secret;
    }

    private void validateSmtpHost(String smtpHost) throws Exception {
        String host = smtpHost == null ? "" : smtpHost.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            throw new IllegalArgumentException("SMTP host is required");
        }
        for (java.net.InetAddress addr : java.net.InetAddress.getAllByName(host)) {
            byte[] raw = addr.getAddress();
            boolean isMetadataOrLinkLocal = addr.isLinkLocalAddress()
                    || (raw.length == 4 && (raw[0] & 0xFF) == 169 && (raw[1] & 0xFF) == 254)
                    || (raw.length == 4 && (raw[0] & 0xFF) == 100 && (raw[1] & 0xFF) >= 64 && (raw[1] & 0xFF) <= 127)
                    || (raw.length == 16 && (raw[0] & 0xFE) == 0xFC);
            if (isMetadataOrLinkLocal) {
                throw new IllegalArgumentException("SMTP host resolves to blocked metadata/link-local address: " + smtpHost);
            }
            if (!allowPrivateWebhooks && (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                    || addr.isSiteLocalAddress() || addr.isMulticastAddress())) {
                throw new IllegalArgumentException("SMTP host resolves to private address: " + smtpHost);
            }
        }
        if (!allowPrivateWebhooks && ("localhost".equals(host) || host.endsWith(".local") || host.endsWith(".internal"))) {
            throw new IllegalArgumentException("SMTP host blocked by SSRF policy: " + smtpHost);
        }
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
            if (!s.isEmpty() && !list.contains(s)) {
                list.add(s);
            }
        }
        return list;
    }
}
