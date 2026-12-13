package com.sqlmanager.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.util.*;

/** Shared destination identity and namespace rules for preflight and task creation. */
@Component
public class MigrationDestinationPlanner {
    private final DataSourceMapper sources;
    private final MigrationProjectMapper projects;
    private final MigrationTaskMapper tasks;
    private final JdbcConnectionFactory connections;

    public MigrationDestinationPlanner(DataSourceMapper sources, MigrationProjectMapper projects,
                                       MigrationTaskMapper tasks, JdbcConnectionFactory connections) {
        this.sources = sources; this.projects = projects; this.tasks = tasks; this.connections = connections;
    }

    public String namespace(MigrationProject project, DataSource destination) {
        String configured = MigrationScopeValidator.trim(project.getDestSchema());
        if (configured != null) return configured.split(",")[0].trim();
        return namespace(destination);
    }

    public String namespace(DataSource source) {
        String type = source.getDbType().toUpperCase(Locale.ROOT);
        if ("MYSQL".equals(type) && MigrationScopeValidator.trim(source.getDbName()) != null) return source.getDbName().trim();
        if (("ORACLE".equals(type) || "DAMENG".equals(type)) && MigrationScopeValidator.trim(source.getUsername()) != null)
            return source.getUsername().trim();
        try (Connection connection = connections.getConnection(source)) {
            return namespace(connection, source.getDbType());
        } catch (Exception failure) { throw new IllegalStateException("无法确认数据库默认 Schema，请显式选择后重试"); }
    }

    public static String namespace(Connection connection, String dbType) throws Exception {
        String schema = MigrationScopeValidator.trim("MYSQL".equalsIgnoreCase(dbType) ? connection.getCatalog() : connection.getSchema());
        if (schema == null) schema = MigrationScopeValidator.trim(connection.getCatalog());
        if (schema == null) throw new IllegalStateException("无法确认数据库默认 Schema");
        return schema;
    }

    public Set<String> occupied(DataSource destination) {
        Map<Long, DataSource> equivalents = new LinkedHashMap<>();
        equivalents.put(destination.getId(), destination);
        List<DataSource> candidates = sources.selectList(null);
        if (candidates != null) for (DataSource candidate : candidates) {
            if (candidate != null && DestinationIdentityGuard.isSameTarget(destination, candidate)) equivalents.put(candidate.getId(), candidate);
        }
        Map<Long, MigrationProject> owners = new LinkedHashMap<>();
        List<MigrationProject> selected = projects.selectList(new LambdaQueryWrapper<MigrationProject>()
                .in(MigrationProject::getDestSourceId, equivalents.keySet()));
        if (selected != null) for (MigrationProject owner : selected) owners.put(owner.getId(), owner);
        Set<String> occupied = new HashSet<>();
        if (owners.isEmpty()) return occupied;
        List<MigrationTask> owned = tasks.selectList(new LambdaQueryWrapper<MigrationTask>().in(MigrationTask::getProjectId, owners.keySet()));
        if (owned != null) for (MigrationTask task : owned) {
            if (task == null || MigrationScopeValidator.trim(task.getDestTable()) == null) continue;
            String schema = MigrationScopeValidator.trim(task.getDestSchema());
            if (schema == null) {
                MigrationProject owner = owners.get(task.getProjectId());
                DataSource source = owner == null ? null : equivalents.get(owner.getDestSourceId());
                if (source == null) throw new IllegalStateException("无法确认已有任务的目标 Schema");
                schema = namespace(owner, source);
            }
            occupied.add(key(schema, task.getDestTable()));
        }
        return occupied;
    }

    public static String key(String schema, String table) {
        return (schema == null ? "" : schema.trim().toLowerCase(Locale.ROOT)) + '\0' + table.trim().toLowerCase(Locale.ROOT);
    }

    /** Planning applies CREATE restrictions only when the execution policy will generate structure. */
    public static boolean shouldGenerateStructure(int mode, int strategy, int conflict, boolean exists) {
        if (mode != 1 && mode != 3) return false;
        switch (strategy) {
            case 2: return true;
            case 3: return false;
            case 4: return !exists;
            default: return !(exists && conflict == 1);
        }
    }
}
