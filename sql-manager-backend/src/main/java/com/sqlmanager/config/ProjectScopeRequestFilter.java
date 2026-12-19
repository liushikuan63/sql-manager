package com.sqlmanager.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.ProjectAccessException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Caches small JSON scope inputs so the ACL interceptor can authorize before MVC consumes the body. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public final class ProjectScopeRequestFilter extends OncePerRequestFilter {
    static final String BODY_PROJECT_ID = "projectAclBodyProjectId";
    static final String BODY_SCOPE_TYPE = "projectAclBodyScopeType";
    static final String BODY_SCOPE_ID = "projectAclBodyScopeId";
    static final String BODY_DATASOURCE_IDS = "projectAclBodyDatasourceIds";
    static final String BODY_SCOPE_INVALID = "projectAclBodyScopeInvalid";
    static final String BODY_FLOW_ID = "projectAclBodyFlowId";
    static final String BODY_ALERT_RULE_ID = "projectAclBodyAlertRuleId";
    private static final int MAX_SCOPE_BODY_BYTES = 16 * 1024 * 1024;
    private static final Pattern POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]{0,18}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> DATASOURCE_KEYS = new java.util.HashSet<>(java.util.Arrays.asList(
            "datasourceId", "dataSourceId", "sourceDatasourceId", "targetDatasourceId",
            "sourceId", "destSourceId", "srcSourceId"));

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contentType = request.getContentType();
        if (uri == null || contentType == null
                || !(contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")
                || contentType.toLowerCase(java.util.Locale.ROOT).contains("+json"))) return true;
        return !(uri.matches(".*/(?:schema|workbench|alerts)(?:/.*)?")
                || uri.matches(".*/projects/preview-ddl")
                || uri.matches(".*/etl(?:/.*)?"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    javax.servlet.FilterChain filterChain) throws javax.servlet.ServletException, IOException {
        byte[] body;
        try {
            body = readBounded(request.getInputStream());
        } catch (BodyTooLarge tooLarge) {
            response.setStatus(413);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(JSON.writeValueAsString(
                    Result.localizedFail(413, "请求体超过项目范围检查上限", "request.body.tooLarge")));
            return;
        }
        HttpServletRequestWrapper replayable = new ReplayableRequest(request, body);
        if (body.length > 0) {
            try {
                JsonNode root = JSON.readTree(body);
                if (root != null && root.isObject()) {
                    try {
                        extractScope(root, replayable);
                    } catch (ProjectAccessException invalidScope) {
                        replayable.setAttribute(BODY_SCOPE_INVALID, Boolean.TRUE);
                    }
                }
            } catch (IOException malformedJson) {
                // Keep the original bytes and let the actual MVC parser return its normal 400.
            }
        }
        filterChain.doFilter(replayable, response);
    }

    private static byte[] readBounded(ServletInputStream input) throws IOException, BodyTooLarge {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > MAX_SCOPE_BODY_BYTES) throw new BodyTooLarge();
            out.write(chunk, 0, read);
        }
        return out.toByteArray();
    }

    private static void extractScope(JsonNode root, HttpServletRequestWrapper request) {
        Set<Long> projectIds = new LinkedHashSet<>();
        addId(projectIds, root.get("projectId"));
        JsonNode nestedProject = root.path("project");
        if (nestedProject.isObject()) {
            addId(projectIds, nestedProject.get("projectId"));
            addId(projectIds, nestedProject.get("id"));
        }
        JsonNode config = root.path("configuration");
        if (config.isObject()) {
            addId(projectIds, config.get("projectId"));
            JsonNode configuredProject = config.path("project");
            if (configuredProject.isObject()) addId(projectIds, configuredProject.get("projectId"));
        }
        String flowId = text(root.get("flowId"));
        String targetFlowId = text(root.get("targetFlowId"));
        if (flowId != null && !flowId.trim().isEmpty()) request.setAttribute(BODY_FLOW_ID, flowId.trim());
        if (targetFlowId != null && !targetFlowId.trim().isEmpty()) request.setAttribute(BODY_FLOW_ID, targetFlowId.trim());
        if (request.getRequestURI() != null && request.getRequestURI().matches(".*/alerts/rules(?:/.*)?")) {
            String ruleId = text(root.get("id"));
            if (ruleId != null && !ruleId.trim().isEmpty()) request.setAttribute(BODY_ALERT_RULE_ID, ruleId.trim());
        }
        String scopeType = text(root.get("scopeType"));
        String scopeId = text(root.get("scopeId"));
        if (scopeType != null) request.setAttribute(BODY_SCOPE_TYPE, scopeType.trim().toUpperCase(java.util.Locale.ROOT));
        if (scopeId != null) request.setAttribute(BODY_SCOPE_ID, scopeId.trim());
        if (("PROJECT".equalsIgnoreCase(scopeType) || "FLOW".equalsIgnoreCase(scopeType)
                || "SCHEDULE".equalsIgnoreCase(scopeType)) && scopeId == null) {
            throw ProjectAccessException.notFound();
        }
        if ("PROJECT".equalsIgnoreCase(scopeType) && scopeId != null) {
            if (root.has("projectId") || (nestedProject.isObject() && (nestedProject.has("projectId") || nestedProject.has("id")))
                    || (config.isObject() && config.has("projectId"))) throw ProjectAccessException.notFound();
            addId(projectIds, root.get("scopeId"));
        }
        if (("GLOBAL".equalsIgnoreCase(scopeType) && scopeId != null)
                || (scopeType != null && !new java.util.HashSet<>(java.util.Arrays.asList(
                "GLOBAL", "PROJECT", "FLOW", "SCHEDULE")).contains(scopeType.trim().toUpperCase(java.util.Locale.ROOT)))) {
            throw ProjectAccessException.notFound();
        }
        if (("FLOW".equalsIgnoreCase(scopeType) || "SCHEDULE".equalsIgnoreCase(scopeType))
                && (scopeId == null || scopeId.trim().isEmpty() || scopeId.trim().length() > 128
                || !scopeId.trim().matches("[A-Za-z0-9_-]{1,128}"))) {
            throw ProjectAccessException.notFound();
        }
        if (projectIds.size() > 1) throw ProjectAccessException.notFound();
        if (!projectIds.isEmpty()) request.setAttribute(BODY_PROJECT_ID, projectIds.iterator().next());

        Set<Long> datasourceIds = new LinkedHashSet<>();
        collectDatasourceIds(root, datasourceIds, 0);
        if (!datasourceIds.isEmpty()) request.setAttribute(BODY_DATASOURCE_IDS, java.util.Collections.unmodifiableSet(datasourceIds));
    }

    private static void collectDatasourceIds(JsonNode node, Set<Long> output, int depth) {
        if (node == null || depth > 3) return;
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                if (DATASOURCE_KEYS.contains(entry.getKey())) addId(output, entry.getValue());
                else if (entry.getValue() != null && entry.getValue().isContainerNode()) {
                    collectDatasourceIds(entry.getValue(), output, depth + 1);
                }
            });
        } else if (node.isArray()) {
            for (JsonNode child : node) collectDatasourceIds(child, output, depth + 1);
        }
    }

    private static void addId(Set<Long> ids, JsonNode value) {
        if (value == null || value.isNull()) return;
        String text = value.isIntegralNumber() ? value.asText() : value.isTextual() ? value.asText().trim() : null;
        if (text == null || !POSITIVE_DECIMAL.matcher(text).matches()) throw ProjectAccessException.notFound();
        try {
            ids.add(Long.valueOf(text));
        } catch (NumberFormatException invalid) {
            throw ProjectAccessException.notFound();
        }
    }

    private static String text(JsonNode value) {
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asText();
    }

    private static final class BodyTooLarge extends Exception { }

    private static final class ReplayableRequest extends HttpServletRequestWrapper {
        private final byte[] bytes;
        ReplayableRequest(HttpServletRequest request, byte[] bytes) { super(request); this.bytes = bytes.clone(); }
        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream source = new ByteArrayInputStream(bytes);
            return new ServletInputStream() {
                @Override public int read() { return source.read(); }
                @Override public boolean isFinished() { return source.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {
                    if (listener == null) throw new IllegalArgumentException("ReadListener is required");
                    try { if (isFinished()) listener.onAllDataRead(); else listener.onDataAvailable(); }
                    catch (IOException failure) { listener.onError(failure); }
                }
            };
        }
        @Override public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
