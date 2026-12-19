package com.sqlmanager.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.entity.ProjectMember;
import com.sqlmanager.service.ProjectAccessService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Project-scoped authorization for the management API (EXP-15A).
 *
 * <p>Runs after JWT/role authentication and before the controller, so an unauthorized caller never
 * reaches project/task/report queries, JDBC or metadata calls. Every decision re-reads the current
 * membership row (revocation is immediate). Non-member, missing project and cross-project ids all
 * produce the same 404 body.
 *
 * <p>The resolved role is published as the {@code projectAclRole} request attribute so read models
 * can apply the minimal-field policy for VIEWER members.
 */
@Component
public class ProjectAclInterceptor implements HandlerInterceptor {

    static final String ROLE_ATTRIBUTE = "projectAclRole";
    public static final String RESOLVED_PROJECT_ATTRIBUTE = "projectAclResolvedProjectId";

    private static final String PROJECT_PATTERN = "/projects/{projectId}";
    private static final String PROJECT_LEGACY_PATTERN = "/projects/{id}";
    private static final String TASK_PATTERN = "/tasks/{taskId}";
    private static final String TASK_PROJECT_PATTERN = "/tasks/project/{projectId}";
    private static final String VALIDATION_TASK_PATTERN = "/validation/{taskId}";
    private static final String VALIDATION_TASK_REPORTS_PATTERN = "/validation/tasks/{taskId}";
    private static final String VALIDATION_REPORT_PATTERN = "/validation/reports/{reportId}";
    private static final String VALIDATION_REPAIR_PATTERN = "/validation/{reportId}";
    private static final String ETL_FLOW_PATTERN = "/etl/flows/{flowId}";
    private static final String ETL_RUN_PATTERN = "/etl/runs/{runId}";
    // EtlScheduleController names this template variable `{id}`, not `{scheduleId}`.
    private static final String ETL_SCHEDULE_PATTERN = "/etl/schedules/{id}";

    private final ProjectAccessService access;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired(required = false)
    private I18nMessageService messages;

    /** EXP-15B: when v8 is installed, a 403 must first write a durable DENIED audit event. */
    @Autowired(required = false)
    private com.sqlmanager.service.audit.OperationEventService operationEvents;

    public ProjectAclInterceptor(ProjectAccessService access, JdbcTemplate jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod()) || PublicEndpointPaths.isPublic(request)
                || !(handler instanceof HandlerMethod)) {
            return true;
        }
        String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null) return true;
        @SuppressWarnings("unchecked")
        Map<String, String> variables = (Map<String, String>) request.getAttribute(
                HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (variables == null) variables = java.util.Collections.emptyMap();

        Object rawUserId = request.getAttribute("userId");
        Object rawRole = request.getAttribute("role");
        if (!(rawUserId instanceof Number) || !(rawRole instanceof String)) return true; // JWT layer reports it
        if (Boolean.TRUE.equals(request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_INVALID))) {
            return reject(request, response, ProjectAccessException.notFound());
        }
        Long userId = ((Number) rawUserId).longValue();
        String globalRole = (String) rawRole;
        try {
            if ("/schema/baselines".equals(pattern) && requestDatasourceIds(request).isEmpty()) {
                access.requireAdmin(globalRole);
            }
            if (isAdminOnlyCollection(pattern, request.getMethod())) access.requireAdmin(globalRole);
            if (pattern.startsWith("/observability/")) access.requireAdmin(globalRole);
            resolveCollections(request, pattern);
            if ("/projects/preview-ddl".equals(pattern)) {
                java.util.Set<Long> datasourceIds = requestDatasourceIds(request);
                if (datasourceIds.isEmpty()) throw ProjectAccessException.notFound();
                access.requireOperator(globalRole);
                Long previewProjectId = access.resolveReadableProjectForDataSources(datasourceIds, userId, globalRole);
                previewProjectId = reconcileExplicitScope(request, pattern, previewProjectId);
                if (previewProjectId != null) {
                    ProjectMember membership = access.requireDataSourcesInProject(
                            previewProjectId, datasourceIds, userId, globalRole);
                    request.setAttribute(RESOLVED_PROJECT_ATTRIBUTE, previewProjectId);
                    request.setAttribute(ROLE_ATTRIBUTE, membership == null ? ProjectAccessService.ADMIN : membership.getRole());
                }
                return true;
            }
            Long projectId = reconcileExplicitScope(request, pattern,
                    resolveProject(request, pattern, variables));
            if (projectId == null) {
                if ("/observability/dashboard/trends".equals(pattern)
                        || "/observability/trends/timeseries".equals(pattern)
                        || "/observability/schedules/dag".equals(pattern)
                        || "/observability/metrics/prometheus".equals(pattern)) access.requireAdmin(globalRole);
                if (isResourceBoundPattern(pattern)) access.requireOperator(globalRole);
                if (isSensitiveUnscopedCollection(pattern)) access.requireAdmin(globalRole);
                // Preflight/create-checked are not id-bound; they authorize inside the controller/service.
                return true;
            }
            ProjectMember membership = authorize(request, pattern, projectId, variables, userId, globalRole);
            request.setAttribute(RESOLVED_PROJECT_ATTRIBUTE, projectId);
            request.setAttribute(ROLE_ATTRIBUTE, membership == null ? ProjectAccessService.ADMIN : membership.getRole());
            validateBodyProjectScope(request, projectId);
            validateDatasourceScope(request, pattern, projectId, userId, globalRole);
            validateAlertScope(request, pattern, projectId, userId, globalRole);
            return true;
        } catch (ProjectAccessException denial) {
            return reject(request, response, denial);
        }
    }

    private ProjectMember authorize(HttpServletRequest request, String pattern, Long projectId,
                                    Map<String, String> variables, Long userId, String globalRole) {
        boolean write = !isReadOnlyRequest(request.getMethod(), pattern);
        boolean repairPath = isRepairPath(pattern);
        if (!write && !repairPath) return access.requireRead(projectId, userId, globalRole);
        boolean ownerOnly = pattern.startsWith("/projects/{projectId}/members")
                || repairPath
                || DELETE_PROJECT.matcher(pattern).matches()
                || isCancel(pattern, variables);
        return ownerOnly ? access.requireOwner(projectId, userId, globalRole)
                : access.requireWrite(projectId, userId, globalRole);
    }

    /** POST routes whose controller contract is explicitly read-only still use project read permission. */
    private static boolean isReadOnlyRequest(String method, String pattern) {
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) return true;
        if (!"POST".equalsIgnoreCase(method)) return false;
        return "/etl/flows/{flowId}/schema-diff".equals(pattern)
                || "/etl/flows/promotion/diff".equals(pattern)
                || "/workbench/explain".equals(pattern);
    }

    private static boolean isRepairPath(String pattern) {
        return pattern.startsWith("/validation/repairs/{repairId}")
                || pattern.startsWith("/validation/reports/{reportId}/repairs");
    }

    /** Cancelling a running migration stays an OWNER/ADMIN action; EDITORs cannot abort work. */
    private static boolean isCancel(String pattern, Map<String, String> variables) {
        return pattern.endsWith("/cancel")
                || ("/tasks/{taskId}/{action}".equals(pattern)
                        && "cancel".equalsIgnoreCase(variables.get("action")));
    }

    private static final java.util.regex.Pattern DELETE_PROJECT =
            java.util.regex.Pattern.compile("^/projects/\\{id\\}$");

    private Long resolveProject(HttpServletRequest request, String pattern, Map<String, String> variables) {
        if ("/projects/preview-ddl".equals(pattern)) return previewProject(variables);
        if (pattern.startsWith(PROJECT_PATTERN) || pattern.startsWith(PROJECT_LEGACY_PATTERN)
                || "/projects/{projectId}/fill-tasks".equals(pattern)
                || "/projects/{projectId}/fix-time-fields".equals(pattern)) {
            return explicitProjectId(request, variables.get("projectId"), variables.get("id"));
        }
        if (pattern.startsWith(TASK_PROJECT_PATTERN)) return explicitProjectId(request, variables.get("projectId"), null);
        if (pattern.startsWith(TASK_PATTERN)) {
            Long taskId = number(variables.get("taskId"), null);
            if (taskId == null) throw ProjectAccessException.notFound();
            return projectOfTask(taskId);
        }
        if (pattern.startsWith(VALIDATION_TASK_REPORTS_PATTERN) || pattern.startsWith(VALIDATION_TASK_PATTERN)) {
            Long taskId = number(variables.get("taskId"), null);
            if (taskId == null) throw ProjectAccessException.notFound();
            return projectOfTask(taskId);
        }
        if (pattern.startsWith(VALIDATION_REPAIR_PATTERN)) {
            Long reportId = number(variables.get("reportId"), null);
            if (reportId == null) throw ProjectAccessException.notFound();
            return projectOfReport(reportId);
        }
        if (pattern.startsWith("/validation/repairs/{repairId}")) {
            return projectOfRepair(variables.get("repairId"));
        }
        if (pattern.startsWith("/validation/reports/{reportId}/repairs")) {
            Long reportId = number(variables.get("reportId"), null);
            if (reportId == null) throw ProjectAccessException.notFound();
            return projectOfReport(reportId);
        }
        if (pattern.startsWith(VALIDATION_REPORT_PATTERN)) {
            Long reportId = number(variables.get("reportId"), null);
            if (reportId == null) throw ProjectAccessException.notFound();
            return projectOfReport(reportId);
        }
        if (pattern.startsWith(ETL_FLOW_PATTERN)) {
            return projectOfEtlFlow(variables.get("flowId"));
        }
        if (pattern.startsWith(ETL_RUN_PATTERN)) {
            return projectOfEtlRun(variables.get("runId"));
        }
        if (pattern.startsWith(ETL_SCHEDULE_PATTERN)) {
            return projectOfEtlSchedule(variables.get("id"));
        }
        if (pattern.startsWith("/schema/") || pattern.startsWith("/workbench/")) {
            return explicitProjectId(request, variables.get("projectId"));
        }
        if (pattern.startsWith("/alerts/")) {
            return alertResourceProject(request, pattern, variables);
        }
        if (pattern.startsWith("/ecosystem/runs/") || pattern.startsWith("/observability/runs/")) {
            return projectOfEtlRun(variables.get("runId"));
        }
        if (pattern.startsWith("/observability/")) {
            access.requireAdmin(String.valueOf(request.getAttribute("role")));
            return null;
        }
        if (pattern.startsWith("/etl/")) {
            // Do not let an ETL resource-bound or project-scoped route fall through to global access
            // just because its handler variable name changed or it lacks a project ID.
            if (pattern.contains("{flowId}")) return projectOfEtlFlow(variables.get("flowId"));
            if (pattern.contains("{runId}")) return projectOfEtlRun(variables.get("runId"));
            if (pattern.contains("{scheduleId}") || pattern.contains("/schedules/{id}")) {
                return projectOfEtlSchedule(variables.get("scheduleId") != null
                        ? variables.get("scheduleId") : variables.get("id"));
            }
            Long flowProject = bodyFlowProject(request);
            if (flowProject != null) return flowProject;
            Long bodyId = bodyProjectId(request);
            Long queryId = queryProjectId(request);
            if (bodyId != null && queryId != null && !bodyId.equals(queryId)) throw ProjectAccessException.notFound();
            Long requested = queryId != null ? queryId : bodyId;
            if (requested != null) return requested;
            if (isEtlAssetPattern(pattern)) return null; // Asset service resolves persisted asset/scope authorization.
            access.requireOperator(String.valueOf(request.getAttribute("role")));
        }
        return null;
    }

    private Long projectOfEtlFlow(String flowId) {
        if (flowId == null || flowId.trim().isEmpty()) throw ProjectAccessException.notFound();
        String trimmed = flowId.trim();
        try {
            java.util.List<Long> mapped = jdbc.queryForList(
                    "SELECT project_id FROM t_etl_flow_project WHERE flow_id = ?", Long.class, trimmed);
            if (!mapped.isEmpty()) return mapped.get(0);
        } catch (org.springframework.dao.DataAccessException missingMappingTable) {
            // Older installations may lack the binding table; the legacy flow table remains
            // authoritative for existence and any legacy project binding.
        }
        try {
            java.util.List<Long> legacy = jdbc.queryForList(
                    "SELECT project_id FROM t_etl_flow WHERE id = ?", Long.class, trimmed);
            if (!legacy.isEmpty()) return legacy.get(0);
        } catch (org.springframework.dao.DataAccessException noLegacyProjectColumn) {
            // Current schemas bind project ownership in t_etl_flow_project instead of t_etl_flow.
        }
        try {
            java.util.List<String> existing = jdbc.queryForList(
                    "SELECT id FROM t_etl_flow WHERE id = ?", String.class, trimmed);
            if (!existing.isEmpty()) return null; // Existing but unbound means GLOBAL.
        } catch (org.springframework.dao.DataAccessException lookupFailed) {
            throw ProjectAccessException.notFound();
        }
        throw ProjectAccessException.notFound();
    }

    private Long projectOfEtlRun(String runId) {
        if (runId == null || runId.trim().isEmpty()) throw ProjectAccessException.notFound();
        try {
            java.util.List<String> flows = jdbc.queryForList(
                    "SELECT flow_id FROM t_etl_run WHERE id = ?", String.class, runId.trim());
            if (flows.isEmpty() || flows.get(0) == null) throw ProjectAccessException.notFound();
            return projectOfEtlFlow(flows.get(0));
        } catch (ProjectAccessException denied) {
            throw denied;
        } catch (org.springframework.dao.DataAccessException lookupFailed) {
            throw ProjectAccessException.notFound();
        }
    }

    private Long projectOfEtlSchedule(String scheduleId) {
        if (scheduleId == null || scheduleId.trim().isEmpty()) throw ProjectAccessException.notFound();
        try {
            java.util.List<String> flows = jdbc.queryForList(
                    "SELECT flow_id FROM t_etl_schedule WHERE id = ?", String.class, scheduleId.trim());
            if (flows.isEmpty() || flows.get(0) == null) throw ProjectAccessException.notFound();
            return projectOfEtlFlow(flows.get(0));
        } catch (ProjectAccessException denied) {
            throw denied;
        } catch (org.springframework.dao.DataAccessException lookupFailed) {
            throw ProjectAccessException.notFound();
        }
    }

    private Long previewProject(Map<String, String> variables) {
        return null;
    }

    private Long projectOfTask(Long taskId) {
        java.util.List<Long> rows = jdbc.queryForList(
                "SELECT project_id FROM t_migration_task WHERE id=? AND deleted=0", Long.class, taskId);
        if (rows.isEmpty() || rows.get(0) == null) throw ProjectAccessException.notFound();
        return rows.get(0);
    }

    /** Repair records are only visible/applicable through their report's project. */
    private Long projectOfRepair(String repairId) {
        if (repairId == null || repairId.trim().isEmpty()) throw ProjectAccessException.notFound();
        java.util.List<Long> reports = jdbc.queryForList(
                "SELECT report_id FROM t_validation_repair WHERE id=?", Long.class, repairId.trim());
        if (reports.isEmpty() || reports.get(0) == null) throw ProjectAccessException.notFound();
        return projectOfReport(reports.get(0));
    }

    private Long projectOfReport(Long reportId) {
        java.util.List<Long> tasks = jdbc.queryForList(
                "SELECT task_id FROM t_validation_report WHERE id=?", Long.class, reportId);
        if (tasks.isEmpty() || tasks.get(0) == null) throw ProjectAccessException.notFound();
        return projectOfTask(tasks.get(0));
    }

    private void validateBodyProjectScope(HttpServletRequest request, Long authorizedProjectId) {
        Long bodyId = bodyProjectId(request);
        if (bodyId != null && !bodyId.equals(authorizedProjectId)) throw ProjectAccessException.notFound();
        Object scopeType = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
        Object scopeId = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
        if (scopeType == null) return;
        String type = String.valueOf(scopeType);
        if ("PROJECT".equals(type)) {
            if (authorizedProjectId == null || !authorizedProjectId.equals(parsePositive(scopeId))) {
                throw ProjectAccessException.notFound();
            }
        } else if ("FLOW".equals(type) || "SCHEDULE".equals(type)) {
            Long resourceProject = "FLOW".equals(type)
                    ? projectOfEtlFlow(String.valueOf(scopeId)) : projectOfEtlSchedule(String.valueOf(scopeId));
            if (authorizedProjectId == null || !authorizedProjectId.equals(resourceProject)) throw ProjectAccessException.notFound();
        }
    }

    private void validateAlertScope(HttpServletRequest request, String pattern, Long projectId,
                                    Long userId, String globalRole) {
        if (pattern == null || !pattern.startsWith("/alerts/")) return;
        Object rawType = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
        Object rawId = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
        if (rawType == null || "GLOBAL".equals(String.valueOf(rawType))) return;
        String type = String.valueOf(rawType);
        if ("PROJECT".equals(type)) throw ProjectAccessException.notFound();
        if ("FLOW".equals(type) || "SCHEDULE".equals(type)) {
            Long resourceProject = "FLOW".equals(type)
                    ? projectOfEtlFlow(String.valueOf(rawId)) : projectOfEtlSchedule(String.valueOf(rawId));
            if (resourceProject == null || (projectId != null && !projectId.equals(resourceProject))) {
                throw ProjectAccessException.notFound();
            }
            access.requireWrite(resourceProject, userId, globalRole);
            return;
        }
        throw ProjectAccessException.notFound();
    }

    private void validateDatasourceScope(HttpServletRequest request, String pattern, Long projectId,
                                         Long userId, String globalRole) {
        if (projectId == null || pattern == null
                || !(pattern.startsWith("/schema/") || pattern.startsWith("/workbench/"))) return;
        java.util.Set<Long> ids = requestDatasourceIds(request);
        if (!ids.isEmpty()) access.requireDataSourcesInProject(projectId, ids, userId, globalRole);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Set<Long> bodyDatasourceIds(HttpServletRequest request) {
        Object value = request.getAttribute(ProjectScopeRequestFilter.BODY_DATASOURCE_IDS);
        return value instanceof java.util.Set ? new java.util.LinkedHashSet<>((java.util.Set<Long>) value)
                : new java.util.LinkedHashSet<>();
    }

    private static Long bodyProjectId(HttpServletRequest request) {
        Object value = request.getAttribute(ProjectScopeRequestFilter.BODY_PROJECT_ID);
        return value instanceof Number ? ((Number) value).longValue() : null;
    }

    private static Long parsePositive(Object value) {
        if (value == null) throw ProjectAccessException.notFound();
        try { long id = Long.parseLong(String.valueOf(value)); if (id > 0L) return id; }
        catch (RuntimeException ignored) { }
        throw ProjectAccessException.notFound();
    }

    private Long reconcileExplicitScope(HttpServletRequest request, String pattern, Long resolvedProjectId) {
        if (pattern != null && "/etl/flows/promotion/diff".equals(pattern)) {
            Long targetFlowProject = bodyFlowProject(request);
            if (targetFlowProject == null) access.requireOperator(String.valueOf(request.getAttribute("role")));
            return targetFlowProject;
        }
        if (pattern != null && "/schema/baselines".equals(pattern)) {
            java.util.Set<Long> datasources = requestDatasourceIds(request);
            if (datasources.isEmpty()) return null;
            return access.resolveReadableProjectForDataSources(datasources, actorId(request),
                    String.valueOf(request.getAttribute("role")));
        }
        Long queryId = queryProjectId(request);
        Long bodyId = bodyProjectId(request);
        Long requested = queryId != null ? queryId : bodyId;
        if (queryId != null && bodyId != null && !queryId.equals(bodyId)) throw ProjectAccessException.notFound();
        if (requested != null && resolvedProjectId != null && !resolvedProjectId.equals(requested)) {
            throw ProjectAccessException.notFound();
        }
        if (requested != null && resolvedProjectId == null && isResourceBoundPattern(pattern)) {
            throw ProjectAccessException.notFound();
        }
        Object scopeType = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
        Object scopeId = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
        if ("FLOW".equals(String.valueOf(scopeType)) || "SCHEDULE".equals(String.valueOf(scopeType))) {
            Long resourceProject = "FLOW".equals(String.valueOf(scopeType))
                    ? projectOfEtlFlow(String.valueOf(scopeId)) : projectOfEtlSchedule(String.valueOf(scopeId));
            if (resourceProject == null) {
                if (requested != null) throw ProjectAccessException.notFound();
                access.requireOperator(String.valueOf(request.getAttribute("role")));
            } else {
                if (requested != null && !requested.equals(resourceProject)) throw ProjectAccessException.notFound();
                resolvedProjectId = resourceProject;
            }
        }
        if (resolvedProjectId == null && requested == null && isDatasourceScopedPattern(pattern)) {
            java.util.Set<Long> ids = requestDatasourceIds(request);
            if (!ids.isEmpty()) resolvedProjectId = access.resolveReadableProjectForDataSources(
                    ids, actorId(request), String.valueOf(request.getAttribute("role")));
        }
        if (pattern != null && pattern.startsWith("/alerts/")) {
            Object type = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
            Object scope = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
            if ("FLOW".equals(String.valueOf(type))) {
                Long resourceProject = projectOfEtlFlow(String.valueOf(scope));
                if (resourceProject == null || (resolvedProjectId != null && !resolvedProjectId.equals(resourceProject))) {
                    throw ProjectAccessException.notFound();
                }
                resolvedProjectId = resourceProject;
            } else if ("SCHEDULE".equals(String.valueOf(type))) {
                Long resourceProject = projectOfEtlSchedule(String.valueOf(scope));
                if (resourceProject == null || (resolvedProjectId != null && !resolvedProjectId.equals(resourceProject))) {
                    throw ProjectAccessException.notFound();
                }
                resolvedProjectId = resourceProject;
            }
        }
        if (requested != null) resolvedProjectId = requested;
        return resolvedProjectId;
    }

    private static boolean isDatasourceScopedPattern(String pattern) {
        return pattern != null && (pattern.startsWith("/schema/") || pattern.startsWith("/workbench/")
                || "/projects/preview-ddl".equals(pattern) || "/schema/baselines".equals(pattern));
    }

    private static java.util.Set<Long> requestDatasourceIds(HttpServletRequest request) {
        java.util.Set<Long> ids = bodyDatasourceIds(request);
        for (String key : new String[]{"datasourceId", "dataSourceId", "sourceDatasourceId",
                "targetDatasourceId", "sourceId", "destSourceId", "srcSourceId"}) {
            String[] values = request.getParameterValues(key);
            if (values == null) continue;
            if (values.length != 1) throw ProjectAccessException.notFound();
            ids.add(parsePositive(values[0]));
        }
        return ids;
    }

    private static Long actorId(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute("userId");
        return value instanceof Number ? ((Number) value).longValue() : null;
    }

    private void resolveCollections(HttpServletRequest request, String pattern) {
        if (pattern == null || !"GET".equalsIgnoreCase(request.getMethod())) return;
        if ("/alerts/rules".equals(pattern)) alertRulesProject(request);
        else if ("/alerts/deliveries".equals(pattern)) alertDeliveriesProject(request);
        else if ("/etl/flows".equals(pattern)) requestedFlowProject(request);
        else if ("/etl/runs".equals(pattern)) requestedRunsProject(request);
        else if ("/etl/schedules".equals(pattern) || "/etl/schedules/topology".equals(pattern)) requestedSchedulesProject(request);
        else if (pattern.startsWith("/observability/")) access.requireAdmin(String.valueOf(request.getAttribute("role")));
    }

    private Long alertRulesProject(HttpServletRequest request) {
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT scope_type,scope_id FROM etl_alert_rule");
        Set<Long> projects = new java.util.LinkedHashSet<>();
        for (Map<String,Object> row : rows) {
            String type = String.valueOf(row.get("scope_type") != null ? row.get("scope_type") : row.get("SCOPE_TYPE"));
            Object raw = row.get("scope_id") != null ? row.get("scope_id") : row.get("SCOPE_ID");
            if ("GLOBAL".equalsIgnoreCase(type)) { access.requireAdmin(String.valueOf(request.getAttribute("role"))); continue; }
            Long project = "FLOW".equalsIgnoreCase(type) ? projectOfEtlFlow(String.valueOf(raw))
                    : "SCHEDULE".equalsIgnoreCase(type) ? projectOfEtlSchedule(String.valueOf(raw)) : null;
            if (project == null) throw ProjectAccessException.notFound();
            projects.add(project);
        }
        requireAllProjectsReadable(projects, request);
        return null;
    }

    private Long alertDeliveriesProject(HttpServletRequest request) {
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT run_id FROM etl_alert_delivery_log WHERE run_id IS NOT NULL");
        Set<Long> projects = new java.util.LinkedHashSet<>();
        for (Map<String,Object> row : rows) {
            Object raw = row.get("run_id") != null ? row.get("run_id") : row.get("RUN_ID");
            Long project = projectOfEtlRun(String.valueOf(raw));
            if (project == null) throw ProjectAccessException.notFound();
            projects.add(project);
        }
        requireAllProjectsReadable(projects, request);
        return null;
    }

    private Long requestedFlowProject(HttpServletRequest request) {
        Long projectId = queryProjectId(request);
        if (projectId == null) return null; // The unscoped collection has already been restricted to ADMIN.
        access.requireActiveProject(projectId);
        return projectId;
    }

    private Long requestedRunsProject(HttpServletRequest request) {
        return resolveListProjectIdsFromFlows("etl-runs", request);
    }

    private Long requestedSchedulesProject(HttpServletRequest request) {
        return resolveListProjectIdsFromFlows("etl-schedules", request);
    }

    private Long resolveListProjectIdsFromFlows(String kind, HttpServletRequest request) {
        List<String> flows = "etl-runs".equals(kind)
                ? jdbc.queryForList("SELECT DISTINCT flow_id FROM t_etl_run", String.class)
                : jdbc.queryForList("SELECT DISTINCT flow_id FROM t_etl_schedule", String.class);
        Set<Long> projects = new java.util.LinkedHashSet<>();
        for (String flow : flows) {
            Long project = projectOfEtlFlow(flow);
            if (project == null) { access.requireAdmin(String.valueOf(request.getAttribute("role"))); continue; }
            projects.add(project);
        }
        requireAllProjectsReadable(projects, request);
        return null;
    }

    private void requireAllProjectsReadable(Set<Long> projects, HttpServletRequest request) {
        Long userId = actorId(request);
        String role = String.valueOf(request.getAttribute("role"));
        for (Long project : projects) access.requireRead(project,userId,role);
    }

    private Long alertResourceProject(HttpServletRequest request, String pattern, Map<String, String> variables) {
        if ("/alerts/rules/{id}".equals(pattern)) {
            Long projectId = projectOfAlertRule(variables.get("id"));
            if (projectId == null) access.requireAdmin(String.valueOf(request.getAttribute("role")));
            return projectId;
        }
        if ("/alerts/channels/{id}".equals(pattern) || "/alerts/channels/{id}/test".equals(pattern)) {
            access.requireOperator(String.valueOf(request.getAttribute("role")));
            return null;
        }
        if ("/alerts/rules".equals(pattern) && "POST".equalsIgnoreCase(request.getMethod())) {
            Object existing = request.getAttribute(ProjectScopeRequestFilter.BODY_ALERT_RULE_ID);
            if (existing != null) {
                Long oldProjectId = projectOfAlertRule(String.valueOf(existing));
                if (oldProjectId == null) {
                    access.requireAdmin(String.valueOf(request.getAttribute("role")));
                    return null;
                }
                Object type = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
                Object scope = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
                if (type == null && "FLOW".equals(String.valueOf(request.getAttribute(ProjectScopeRequestFilter.BODY_FLOW_ID)))) {
                    // Invalid/unparsed legacy scope must never be treated as a project transfer.
                    throw ProjectAccessException.notFound();
                }
                Long newProjectId = "FLOW".equals(String.valueOf(type))
                        ? projectOfEtlFlow(String.valueOf(scope))
                        : "SCHEDULE".equals(String.valueOf(type))
                        ? projectOfEtlSchedule(String.valueOf(scope))
                        : oldProjectId;
                if (!oldProjectId.equals(newProjectId)) throw ProjectAccessException.notFound();
                return oldProjectId;
            }
        }
        Object type = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_TYPE);
        Object scope = request.getAttribute(ProjectScopeRequestFilter.BODY_SCOPE_ID);
        if (type == null) {
            if ("/alerts/rules".equals(pattern) && "POST".equalsIgnoreCase(request.getMethod())) {
                access.requireAdmin(String.valueOf(request.getAttribute("role")));
            }
            return null;
        }
        if ("FLOW".equals(String.valueOf(type)) || "SCHEDULE".equals(String.valueOf(type))) {
            Long projectId = "FLOW".equals(String.valueOf(type))
                    ? projectOfEtlFlow(String.valueOf(scope)) : projectOfEtlSchedule(String.valueOf(scope));
            if (projectId == null) access.requireAdmin(String.valueOf(request.getAttribute("role")));
            return projectId;
        }
        if ("GLOBAL".equalsIgnoreCase(String.valueOf(type))) {
            access.requireAdmin(String.valueOf(request.getAttribute("role")));
            return null;
        }
        if ("FLOW".equals(String.valueOf(type))) return projectOfEtlFlow(String.valueOf(scope));
        if ("SCHEDULE".equals(String.valueOf(type))) return projectOfEtlSchedule(String.valueOf(scope));
        throw ProjectAccessException.notFound();
    }

    private Long projectOfAlertRule(String id) {
        if (id == null || id.trim().isEmpty()) throw ProjectAccessException.notFound();
        try {
            java.util.List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT scope_type,scope_id FROM etl_alert_rule WHERE id=?", id.trim());
            if (rows.isEmpty()) throw ProjectAccessException.notFound();
            String type = String.valueOf(rows.get(0).get("scope_type") != null
                    ? rows.get(0).get("scope_type") : rows.get(0).get("SCOPE_TYPE"));
            Object raw = rows.get(0).get("scope_id") != null ? rows.get(0).get("scope_id") : rows.get(0).get("SCOPE_ID");
            if ("GLOBAL".equalsIgnoreCase(type)) return null;
            if ("FLOW".equalsIgnoreCase(type)) return projectOfEtlFlow(String.valueOf(raw));
            if ("SCHEDULE".equalsIgnoreCase(type)) return projectOfEtlSchedule(String.valueOf(raw));
            throw ProjectAccessException.notFound();
        } catch (ProjectAccessException denied) {
            throw denied;
        } catch (org.springframework.dao.DataAccessException lookupFailed) {
            throw ProjectAccessException.notFound();
        }
    }

    private Long bodyFlowProject(HttpServletRequest request) {
        Object rawFlowId = request.getAttribute(ProjectScopeRequestFilter.BODY_FLOW_ID);
        return rawFlowId == null ? null : projectOfEtlFlow(String.valueOf(rawFlowId));
    }

    private static boolean isEtlAssetPattern(String pattern) {
        return pattern != null && pattern.startsWith("/etl/assets");
    }

    private static boolean isAdminOnlyCollection(String pattern, String method) {
        if (pattern == null || !"GET".equalsIgnoreCase(method)) return false;
        return "/alerts/rules".equals(pattern) || "/alerts/deliveries".equals(pattern)
                || "/alerts/channels".equals(pattern) || "/etl/flows".equals(pattern)
                || "/etl/runs".equals(pattern) || "/etl/schedules".equals(pattern)
                || "/etl/schedules/topology".equals(pattern);
    }

    private static boolean isSensitiveUnscopedCollection(String pattern) {
        return pattern != null && ("/schema/baselines".equals(pattern)
                || isAdminOnlyCollection(pattern, "GET"));
    }

    private static boolean isResourceBoundPattern(String pattern) {
        return pattern != null && (pattern.startsWith("/tasks/{taskId}")
                || pattern.startsWith("/validation/") || pattern.startsWith(ETL_FLOW_PATTERN)
                || pattern.startsWith(ETL_RUN_PATTERN) || pattern.startsWith(ETL_SCHEDULE_PATTERN)
                || pattern.startsWith("/ecosystem/runs/") || pattern.startsWith("/observability/runs/"));
    }

    private static Long explicitProjectId(HttpServletRequest request, String... pathValues) {
        Long resolved = null;
        for (String pathValue : pathValues) {
            if (pathValue == null) continue;
            Long parsed = number(pathValue, null);
            if (resolved != null && !resolved.equals(parsed)) throw ProjectAccessException.notFound();
            resolved = parsed;
        }
        Long query = queryProjectId(request);
        if (resolved != null && query != null && !resolved.equals(query)) throw ProjectAccessException.notFound();
        return resolved != null ? resolved : query;
    }

    private static Long queryProjectId(HttpServletRequest request) {
        if (request == null) return null;
        String[] values = request.getParameterValues("projectId");
        if (values == null) return null;
        if (values.length != 1) throw ProjectAccessException.notFound();
        return number(values[0], null);
    }

    private static Long number(String first, String second) {
        String value = first != null ? first : second;
        if (value == null) return null;
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0L) throw ProjectAccessException.notFound();
            return parsed;
        } catch (NumberFormatException invalid) {
            throw ProjectAccessException.notFound();
        }
    }

    private boolean reject(HttpServletRequest request, HttpServletResponse response,
                           ProjectAccessException denial) throws Exception {
        if (denial.getStatus() == 403 && operationEvents != null && schema8Installed()) {
            try {
                java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
                detail.put("messageKey", denial.getMessageKey());
                detail.put("path", request.getRequestURI());
                detail.put("method", request.getMethod());
                operationEvents.appendDenied(actorId(request), "HTTP_DENIED",
                        "REQUEST_PATH", String.valueOf(request.getAttribute(
                                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)), detail);
            } catch (com.sqlmanager.service.audit.AuditUnavailableException unavailable) {
                response.setStatus(503);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Result.localizedFail(503, "审计服务不可用，操作已取消", "audit.unavailable")));
                return false;
            }
        }
        response.setStatus(denial.getStatus());
        response.setContentType("application/json;charset=UTF-8");
        String message = messages == null ? denial.getMessage()
                : messages.get(denial.getMessageKey(), denial.getMessage());
        response.getWriter().write(objectMapper.writeValueAsString(
                Result.localizedFail(denial.getStatus(), message, denial.getMessageKey())));
        return false;
    }

    private boolean schema8Installed() {
        try {
            Integer version = jdbc.queryForObject("SELECT schema_version FROM t_management_schema_version"
                    + " WHERE scope='management'", Integer.class);
            return version != null && version >= 8;
        } catch (org.springframework.dao.DataAccessException missing) {
            return false;
        }
    }
}
