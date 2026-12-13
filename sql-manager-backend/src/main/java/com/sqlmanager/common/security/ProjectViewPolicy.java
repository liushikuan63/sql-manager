package com.sqlmanager.common.security;

import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-model policy for project paths (EXP-15A).
 *
 * <p>{@link #projectRole()} is the effective role published by {@code ProjectAclInterceptor} after
 * the membership check. A VIEWER member only receives the minimal summary: no source identifiers,
 * schema/table names, filters, diagnostics or error text. Outside a web request (unit tests that
 * call controllers directly) the policy resolves to the full view.
 */
public final class ProjectViewPolicy {

    public static final String ROLE_ATTRIBUTE = "projectAclRole";

    private ProjectViewPolicy() {
    }

    public static String projectRole() {
        Object role = attribute(ROLE_ATTRIBUTE);
        return role instanceof String ? (String) role : null;
    }

    public static Long userId() {
        Object userId = attribute("userId");
        return userId instanceof Number ? ((Number) userId).longValue() : null;
    }

    public static String globalRole() {
        Object role = attribute("role");
        return role instanceof String ? (String) role : null;
    }

    /** True only for an authenticated request whose effective project role is VIEWER. */
    public static boolean minimalView() {
        return "VIEWER".equals(projectRole());
    }

    public static Map<String, Object> projectSummary(MigrationProject project) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", project.getId());
        view.put("name", project.getName());
        view.put("description", project.getDescription());
        view.put("status", project.getStatus());
        view.put("createTime", project.getCreateTime());
        view.put("updateTime", project.getUpdateTime());
        return view;
    }

    public static Map<String, Object> taskSummary(MigrationTask task) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", task.getId());
        view.put("projectId", task.getProjectId());
        view.put("status", task.getStatus());
        view.put("migrateMode", task.getMigrateMode());
        view.put("totalRows", task.getTotalRows());
        view.put("migratedRows", task.getMigratedRows());
        view.put("startTime", task.getStartTime());
        view.put("endTime", task.getEndTime());
        view.put("createTime", task.getCreateTime());
        view.put("updateTime", task.getUpdateTime());
        return view;
    }

    private static Object attribute(String name) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes)) return null;
        return ((ServletRequestAttributes) attributes).getRequest().getAttribute(name);
    }
}
