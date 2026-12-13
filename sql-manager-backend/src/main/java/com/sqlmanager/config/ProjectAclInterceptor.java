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
import java.util.Map;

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

    private static final String PROJECT_PATTERN = "/projects/{projectId}";
    private static final String PROJECT_LEGACY_PATTERN = "/projects/{id}";
    private static final String TASK_PATTERN = "/tasks/{taskId}";
    private static final String TASK_PROJECT_PATTERN = "/tasks/project/{projectId}";
    private static final String VALIDATION_TASK_PATTERN = "/validation/{taskId}";
    private static final String VALIDATION_TASK_REPORTS_PATTERN = "/validation/tasks/{taskId}";
    private static final String VALIDATION_REPORT_PATTERN = "/validation/reports/{reportId}";
    private static final String VALIDATION_REPAIR_PATTERN = "/validation/{reportId}";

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
        Long userId = ((Number) rawUserId).longValue();
        String globalRole = (String) rawRole;
        try {
            if ("/projects/preview-ddl".equals(pattern)) {
                access.requireOperator(globalRole);
                return true;
            }
            Long projectId = resolveProject(pattern, variables);
            if (projectId == null) {
                // Preflight/create-checked are not id-bound; they authorize inside the controller/service.
                return true;
            }
            ProjectMember membership = authorize(request, pattern, projectId, variables, userId, globalRole);
            request.setAttribute(ROLE_ATTRIBUTE, membership == null ? ProjectAccessService.ADMIN : membership.getRole());
            return true;
        } catch (ProjectAccessException denial) {
            return reject(request, response, denial);
        }
    }

    private ProjectMember authorize(HttpServletRequest request, String pattern, Long projectId,
                                    Map<String, String> variables, Long userId, String globalRole) {
        boolean write = !("GET".equalsIgnoreCase(request.getMethod()) || "HEAD".equalsIgnoreCase(request.getMethod()));
        boolean repairPath = isRepairPath(pattern);
        if (!write && !repairPath) return access.requireRead(projectId, userId, globalRole);
        boolean ownerOnly = pattern.startsWith("/projects/{projectId}/members")
                || repairPath
                || DELETE_PROJECT.matcher(pattern).matches()
                || isCancel(pattern, variables);
        return ownerOnly ? access.requireOwner(projectId, userId, globalRole)
                : access.requireWrite(projectId, userId, globalRole);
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

    private Long resolveProject(String pattern, Map<String, String> variables) {
        if ("/projects/preview-ddl".equals(pattern)) return previewProject(variables);
        if (pattern.startsWith(PROJECT_PATTERN) || pattern.startsWith(PROJECT_LEGACY_PATTERN)
                || "/projects/{projectId}/fill-tasks".equals(pattern)
                || "/projects/{projectId}/fix-time-fields".equals(pattern)) {
            return number(variables.get("projectId"), variables.get("id"));
        }
        if (pattern.startsWith(TASK_PROJECT_PATTERN)) return number(variables.get("projectId"), null);
        if (pattern.startsWith(TASK_PATTERN)) {
            Long taskId = number(variables.get("taskId"), null);
            return taskId == null ? null : projectOfTask(taskId);
        }
        if (pattern.startsWith(VALIDATION_TASK_REPORTS_PATTERN) || pattern.startsWith(VALIDATION_TASK_PATTERN)) {
            Long taskId = number(variables.get("taskId"), null);
            return taskId == null ? null : projectOfTask(taskId);
        }
        if (pattern.startsWith(VALIDATION_REPAIR_PATTERN)) {
            Long reportId = number(variables.get("reportId"), null);
            return reportId == null ? null : projectOfReport(reportId);
        }
        if (pattern.startsWith("/validation/repairs/{repairId}")) {
            return projectOfRepair(variables.get("repairId"));
        }
        if (pattern.startsWith("/validation/reports/{reportId}/repairs")) {
            Long reportId = number(variables.get("reportId"), null);
            return reportId == null ? null : projectOfReport(reportId);
        }
        if (pattern.startsWith(VALIDATION_REPORT_PATTERN)) {
            Long reportId = number(variables.get("reportId"), null);
            return reportId == null ? null : projectOfReport(reportId);
        }
        return null;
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

    private static Long number(String first, String second) {
        String value = first != null ? first : second;
        if (value == null) return null;
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException invalid) {
            return null;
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

    private static Long actorId(HttpServletRequest request) {
        Object value = request.getAttribute("userId");
        return value instanceof Number ? ((Number) value).longValue() : null;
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
