package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.common.util.TimeFieldResolver;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.MigrationMode;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.TargetTablePlanner;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.*;

/**
 * 迁移项目管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/projects")
@Api(tags = "迁移项目管理")
public class ProjectController {

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private MigrationTaskMapper taskMapper;

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private MetadataExtractorFactory metadataExtractorFactory;

    @Autowired
    private DDLGeneratorFactory ddlGeneratorFactory;

    @Autowired
    private TargetTablePlanner targetTablePlanner;

    @Autowired
    private JdbcConnectionFactory jdbcConnectionFactory;

    @Autowired
    private MigrationShardCkptMapper shardCkptMapper;

    /** 任务未显式指定 batchSize 时的默认批次大小（行），application.yml migration.default-batch-size 可配 */
    @Value("${migration.default-batch-size:10000}")
    private int defaultBatchSize;

    @ApiOperation("分页查询项目列表（含任务统计）")
    @GetMapping
    public Result<?> list(@RequestParam(required = false) String name,
                          @RequestParam(defaultValue = "1") Integer page,
                          @RequestParam(defaultValue = "10") Integer size) {
        Page<MigrationProject> pageObj = new Page<>(page, size);
        LambdaQueryWrapper<MigrationProject> wrapper = new LambdaQueryWrapper<>();
        if (name != null && !name.isEmpty()) {
            wrapper.like(MigrationProject::getName, name);
        }
        wrapper.orderByDesc(MigrationProject::getCreateTime);
        Page<MigrationProject> result = projectMapper.selectPage(pageObj, wrapper);

        // 为每个项目附加任务统计信息
        java.util.List<java.util.Map<String, Object>> records = new java.util.ArrayList<>();
        for (MigrationProject p : result.getRecords()) {
            java.util.Map<String, Object> record = new java.util.HashMap<>();
            record.put("id", p.getId());
            record.put("name", p.getName());
            record.put("srcSourceId", p.getSrcSourceId());
            record.put("destSourceId", p.getDestSourceId());
            record.put("srcSchema", p.getSrcSchema());
            record.put("destSchema", p.getDestSchema());
            record.put("status", p.getStatus());
            record.put("conflictStrategy", p.getConflictStrategy());
            record.put("createTableStrategy", p.getCreateTableStrategy());
            record.put("description", p.getDescription());
            record.put("createBy", p.getCreateBy());
            record.put("createTime", p.getCreateTime());
            record.put("updateTime", p.getUpdateTime());

            // 查询任务统计
            java.util.List<MigrationTask> tasks = taskMapper.selectList(
                    new LambdaQueryWrapper<MigrationTask>()
                            .eq(MigrationTask::getProjectId, p.getId())
                            .select(MigrationTask::getStatus));
            int total = tasks.size();
            int failedCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 4).count();
            int runningCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 2).count();
            int completedCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 3).count();
            int pendingCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 1).count();
            int queuedCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 7).count();
            int cancellingCount = (int) tasks.stream().filter(t -> t.getStatus() != null && t.getStatus() == 8).count();
            record.put("taskTotal", total);
            record.put("taskFailed", failedCount);
            record.put("taskRunning", runningCount);
            record.put("taskCompleted", completedCount);
            record.put("taskPending", pendingCount);
            record.put("taskQueued", queuedCount);
            record.put("taskCancelling", cancellingCount);
            records.add(record);
        }

        java.util.Map<String, Object> pageResult = new java.util.HashMap<>();
        pageResult.put("records", records);
        pageResult.put("total", result.getTotal());
        pageResult.put("size", result.getSize());
        pageResult.put("current", result.getCurrent());
        return Result.success(pageResult);
    }

    @ApiOperation("获取项目详情")
    @GetMapping("/{id}")
    public Result<MigrationProject> detail(@PathVariable Long id) {
        return Result.success(projectMapper.selectById(id));
    }

    @ApiOperation("创建迁移项目")
    @PostMapping
    @Transactional
    public Result<?> create(@RequestBody MigrationProject project,
                            @RequestAttribute("userId") Long userId) {
        if (project.getSrcSourceId() == null || project.getDestSourceId() == null) {
            return Result.fail(400, "必须指定源数据源和目标数据源");
        }
        if (project.getSrcSourceId().equals(project.getDestSourceId())) {
            return Result.fail(400, "源数据源和目标数据源不能相同");
        }
        // Lock in a stable order. Data-source deletion uses the same source row lock,
        // so it cannot pass its reference check while this project is being inserted.
        Long firstId = Math.min(project.getSrcSourceId(), project.getDestSourceId());
        Long secondId = Math.max(project.getSrcSourceId(), project.getDestSourceId());
        DataSource first = dataSourceMapper.selectActiveByIdForUpdate(firstId);
        DataSource second = dataSourceMapper.selectActiveByIdForUpdate(secondId);
        if (first == null || second == null) {
            return Result.fail(404, "源数据源或目标数据源不存在");
        }
        project.setCreateBy(userId);
        project.setStatus(1);
        projectMapper.insert(project);
        return Result.success(project);
    }

    @ApiOperation("修改迁移项目（名称/备注/建表策略/冲突策略）")
    @PutMapping("/{id}")
    public Result<?> update(@PathVariable Long id, @RequestBody MigrationProject body) {
        MigrationProject existing = projectMapper.selectById(id);
        if (existing == null) {
            return Result.fail(404, "项目不存在");
        }
        // 仅开放安全字段修改：源/目标数据源与 Schema 已被项目下任务引用，
        // 中途变更会造成任务与项目配置不一致，故不提供修改
        if (body.getName() != null && body.getName().trim().isEmpty()) {
            return Result.fail(400, "项目名称不能为空");
        }
        MigrationProject update = new MigrationProject();
        update.setId(id);
        if (body.getName() != null) {
            update.setName(body.getName().trim());
        }
        update.setDescription(body.getDescription());
        update.setCreateTableStrategy(body.getCreateTableStrategy());
        update.setConflictStrategy(body.getConflictStrategy());
        projectMapper.updateById(update);
        return Result.success(projectMapper.selectById(id));
    }

    @ApiOperation("批量创建任务（项目创建后为每张表生成任务）")
    @PostMapping("/{projectId}/tasks")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result<?> batchCreateTasks(@PathVariable Long projectId,
                                      @RequestBody List<Map<String, Object>> taskList) {
        if (taskList == null) {
            return Result.localizedFail(400, "任务列表不能为空",
                    "project.task.requestRequired");
        }
        MigrationProject observedProject = projectMapper.selectById(projectId);
        if (observedProject == null) {
            return Result.fail(404, "项目不存在");
        }
        DataSource observedDestination = dataSourceMapper.selectById(observedProject.getDestSourceId());
        if (observedDestination == null) {
            return Result.localizedFail(404, "目标数据源不存在",
                    "project.task.destinationSourceMissing");
        }
        try (DestinationIdentityGuard.Lease destinationLease =
                     DestinationIdentityGuard.acquire(observedDestination)) {
            destinationLease.releaseAfterTransaction();
            MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
            if (project == null) {
                return Result.fail(404, "项目不存在");
            }
            DataSource destDs = dataSourceMapper.selectById(project.getDestSourceId());
            if (destDs == null) {
                return Result.localizedFail(404, "目标数据源不存在",
                        "project.task.destinationSourceMissing");
            }
            if (!Objects.equals(observedProject.getDestSourceId(), project.getDestSourceId())
                    || !DestinationIdentityGuard.isSameTarget(observedDestination, destDs)) {
                return Result.localizedFail(409, "项目目标数据源在创建任务期间发生变化，请重试",
                        "project.task.destinationChanged");
            }
        List<String> sourceTables = new ArrayList<>();
        List<String> requestedSchemas = new ArrayList<>();
        List<String> destinationTables = new ArrayList<>();
        for (Map<String, Object> taskMap : taskList) {
            if (taskMap == null) {
                return Result.localizedFail(400, "任务配置不能为空",
                        "project.task.requestRequired");
            }
            String srcTable = trimToNull(Objects.toString(taskMap.get("srcTable"), null));
            if (srcTable == null) {
                return Result.localizedFail(400, "源表不能为空",
                        "project.task.sourceRequired");
            }
            String destTable = trimToNull(Objects.toString(taskMap.get("destTable"), null));
            if (destTable == null) {
                return Result.localizedFail(400, "目标表不能为空",
                        "project.task.destinationRequired");
            }
            sourceTables.add(srcTable);
            requestedSchemas.add(Objects.toString(taskMap.get("destSchema"), "").trim());
            destinationTables.add(destTable);
        }

        List<Integer> migrationModes = new ArrayList<>();
        try {
            for (Map<String, Object> taskMap : taskList) {
                int mode = Integer.parseInt(taskMap.getOrDefault("migrateMode", "3").toString());
                migrationModes.add(MigrationMode.requireValid(mode));
            }
        } catch (RuntimeException e) {
            return Result.fail(400, "迁移模式无效：仅支持 1（仅结构）、2（仅数据）或 3（结构和数据）");
        }

            DestinationScope destinationScope = loadDestinationScope(project, destDs);
            Map<Long, String> defaultNamespaces = new HashMap<>();
            Set<String> occupiedTargets = collectOccupiedTargets(destinationScope, defaultNamespaces);
            String defaultNamespace = resolveDefaultTargetNamespace(project, destDs, defaultNamespaces);
            if (defaultNamespace == null && containsBlank(requestedSchemas)) {
                return Result.localizedFail(422, "无法确定目标库默认 Schema 或数据库名",
                        "project.task.destinationNamespaceRequired");
            }

            List<String> destinationSchemas = new ArrayList<>();
            for (int taskIndex = 0; taskIndex < destinationTables.size(); taskIndex++) {
                String destSchema = effectiveTargetSchema(requestedSchemas.get(taskIndex), defaultNamespace);
                String destTable = destinationTables.get(taskIndex);
                if (!occupiedTargets.add(normalizedTargetKey(destSchema, destTable))) {
                    String displayName = targetDisplayName(destSchema, destTable);
                    return Result.localizedFail(409, "目标表已被其他迁移任务使用: " + displayName,
                            "project.task.destinationConflict", displayName);
                }
                destinationSchemas.add(destSchema);
            }
        // v3.24 列存在性校验/自动纠正：打开一次源连接，逐表按时间列探测（TimeFieldResolver）纠正 timeField，
        // 避免「批量把不存在的时间字段（如 DRUNSTART）套到所有表」→ ORA-00904 全量失败；单表元数据失败则降级保留原始配置不阻断
        Connection srcConn = null;
        MetadataExtractor extractor = null;
        try {
            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            if (srcDs != null) {
                srcConn = jdbcConnectionFactory.getConnection(srcDs);
                extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            }
        } catch (Exception ex) {
            log.warn("打开源连接失败，跳过时间列校验（保留原始配置）: projectId={}, {}", projectId, ex.getMessage());
        }

        List<MigrationTask> created = new ArrayList<>();
        try {
            for (int taskIndex = 0; taskIndex < taskList.size(); taskIndex++) {
                Map<String, Object> taskMap = taskList.get(taskIndex);
                MigrationTask task = new MigrationTask();
                task.setProjectId(projectId);
                String srcSchema = Objects.toString(taskMap.get("srcSchema"), "").trim();
                String srcTable = sourceTables.get(taskIndex);
                task.setSrcSchema(srcSchema);
                task.setSrcTable(srcTable);
                task.setDestSchema(destinationSchemas.get(taskIndex));
                task.setDestTable(destinationTables.get(taskIndex));
                task.setMigrateMode(migrationModes.get(taskIndex));
                task.setBatchSize(Integer.parseInt(taskMap.getOrDefault("batchSize", String.valueOf(defaultBatchSize)).toString()));
                task.setTimeStart((String) taskMap.getOrDefault("timeStart", null));
                task.setTimeEnd((String) taskMap.getOrDefault("timeEnd", null));
                // v3.19 按时间范围迁移：timeField/timeStart/timeEnd 均可空=整表迁移；
                // v3.24 时间列名合法性 + 源表列存在性校验（自动纠正为真实时间列首列，无则清空回整表）
                String preferred = (String) taskMap.getOrDefault("timeField", null);
                task.setTimeField(resolveTimeField(srcConn, extractor, srcSchema, srcTable, preferred, srcTable));
                task.setStatus(1); // 待执行
                taskMapper.insert(task);
                created.add(task);
            }
        } finally {
            try { if (srcConn != null) srcConn.close(); } catch (Exception ignore) { }
        }
            return Result.success(created);
        } catch (DestinationNamespaceException e) {
            return Result.localizedFail(422, "无法确定目标库默认 Schema 或数据库名",
                    "project.task.destinationNamespaceRequired");
        }
    }

    private static String normalizedTargetKey(String schema, String table) {
        String normalizedSchema = schema == null ? "" : schema.trim().toLowerCase(Locale.ROOT);
        String normalizedTable = table == null ? "" : table.trim().toLowerCase(Locale.ROOT);
        return normalizedSchema + '\0' + normalizedTable;
    }

    private static String targetDisplayName(String schema, String table) {
        String trimmedSchema = schema == null ? "" : schema.trim();
        String trimmedTable = table == null ? "" : table.trim();
        return trimmedSchema.isEmpty() ? trimmedTable : trimmedSchema + "." + trimmedTable;
    }

    private String resolveDefaultTargetNamespace(MigrationProject project, DataSource destination) {
        String configured = trimToNull(firstSchema(project.getDestSchema()));
        if (configured != null) {
            return configured;
        }
        String dbType = destination.getDbType() == null
                ? "" : destination.getDbType().trim().toUpperCase(Locale.ROOT);
        if ("MYSQL".equals(dbType)) {
            String database = trimToNull(destination.getDbName());
            if (database != null) {
                return database;
            }
        }
        if ("ORACLE".equals(dbType) || "DAMENG".equals(dbType)) {
            String username = trimToNull(destination.getUsername());
            if (username != null) {
                return username;
            }
        }
        try (Connection connection = jdbcConnectionFactory.getConnection(destination)) {
            String namespace = trimToNull(connection.getSchema());
            if (namespace == null) {
                namespace = trimToNull(connection.getCatalog());
            }
            if (namespace == null && ("ORACLE".equals(dbType) || "DAMENG".equals(dbType))) {
                namespace = trimToNull(connection.getMetaData().getUserName());
            }
            return namespace;
        } catch (Exception e) {
            log.warn("无法解析目标库默认命名空间: sourceId={}, dbType={}, reason={}",
                    destination.getId(), dbType, e.getMessage());
            return null;
        }
    }

    private String resolveDefaultTargetNamespace(MigrationProject project, DataSource destination,
                                                 Map<Long, String> resolvedNamespaces) {
        Long projectId = project.getId();
        if (projectId != null && resolvedNamespaces.containsKey(projectId)) {
            return resolvedNamespaces.get(projectId);
        }
        String namespace = resolveDefaultTargetNamespace(project, destination);
        if (projectId != null) {
            resolvedNamespaces.put(projectId, namespace);
        }
        return namespace;
    }

    private DestinationScope loadDestinationScope(MigrationProject currentProject,
                                                  DataSource currentDestination) {
        Map<Long, DataSource> equivalentSources = new LinkedHashMap<>();
        if (currentDestination.getId() != null) {
            equivalentSources.put(currentDestination.getId(), currentDestination);
        }
        List<DataSource> allSources = dataSourceMapper.selectList(null);
        if (allSources != null) {
            for (DataSource candidate : allSources) {
                if (candidate != null && candidate.getId() != null
                        && DestinationIdentityGuard.isSameTarget(currentDestination, candidate)) {
                    equivalentSources.put(candidate.getId(), candidate);
                }
            }
        }

        Map<Long, MigrationProject> projects = new LinkedHashMap<>();
        if (currentProject.getId() != null) {
            projects.put(currentProject.getId(), currentProject);
        }
        if (!equivalentSources.isEmpty()) {
            List<MigrationProject> destinationProjects = projectMapper.selectList(
                    new LambdaQueryWrapper<MigrationProject>()
                            .in(MigrationProject::getDestSourceId, equivalentSources.keySet()));
            if (destinationProjects != null) {
                for (MigrationProject project : destinationProjects) {
                    if (project != null && project.getId() != null) {
                        projects.put(project.getId(), project);
                    }
                }
            }
        }

        List<MigrationTask> tasks = Collections.emptyList();
        if (!projects.isEmpty()) {
            List<MigrationTask> selectedTasks = taskMapper.selectList(
                    new LambdaQueryWrapper<MigrationTask>()
                            .in(MigrationTask::getProjectId, projects.keySet()));
            if (selectedTasks != null) {
                tasks = selectedTasks;
            }
        }
        return new DestinationScope(equivalentSources, projects, tasks);
    }

    private Set<String> collectOccupiedTargets(DestinationScope scope,
                                               Map<Long, String> defaultNamespaces) {
        Set<String> occupiedTargets = new HashSet<>();
        for (MigrationTask task : scope.tasks) {
            if (task == null || trimToNull(task.getDestTable()) == null) {
                continue;
            }
            String schema = trimToNull(task.getDestSchema());
            if (schema == null) {
                MigrationProject owner = scope.projects.get(task.getProjectId());
                if (owner == null) {
                    throw new DestinationNamespaceException();
                }
                DataSource destination = scope.sources.get(owner.getDestSourceId());
                if (destination == null) {
                    throw new DestinationNamespaceException();
                }
                schema = resolveDefaultTargetNamespace(owner, destination, defaultNamespaces);
                if (schema == null) {
                    throw new DestinationNamespaceException();
                }
            }
            occupiedTargets.add(normalizedTargetKey(schema, task.getDestTable()));
        }
        return occupiedTargets;
    }

    private static String effectiveTargetSchema(String requestedSchema, String defaultNamespace) {
        String explicit = trimToNull(requestedSchema);
        return explicit != null ? explicit : defaultNamespace;
    }

    private static boolean containsBlank(Collection<String> values) {
        for (String value : values) {
            if (trimToNull(value) == null) {
                return true;
            }
        }
        return false;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static final class DestinationScope {
        private final Map<Long, DataSource> sources;
        private final Map<Long, MigrationProject> projects;
        private final List<MigrationTask> tasks;

        private DestinationScope(Map<Long, DataSource> sources,
                                 Map<Long, MigrationProject> projects,
                                 List<MigrationTask> tasks) {
            this.sources = sources;
            this.projects = projects;
            this.tasks = tasks;
        }
    }

    private static final class DestinationNamespaceException extends RuntimeException {
    }

    @ApiOperation("删除迁移项目")
    @DeleteMapping("/{id}")
    @Transactional
    public Result<?> delete(@PathVariable Long id) {
        // Task scheduling locks this row before moving a task to queued, which makes
        // the active-task check below authoritative for the whole deletion operation.
        MigrationProject project = projectMapper.selectActiveByIdForUpdate(id);
        if (project == null) {
            return Result.fail(404, "项目不存在");
        }
        List<MigrationTask> tasks = taskMapper.selectList(
                new LambdaQueryWrapper<MigrationTask>().eq(MigrationTask::getProjectId, id));
        boolean hasActiveTask = tasks.stream().anyMatch(task -> task.getStatus() != null
                && (task.getStatus() == 2 || task.getStatus() == 5 || task.getStatus() == 7 || task.getStatus() == 8));
        if (hasActiveTask) {
            return Result.fail(409, "项目存在运行中、暂停中、排队中或取消收尾中的任务，请先取消并等待收尾完成后再删除");
        }

        if (!tasks.isEmpty()) {
            List<Long> taskIds = new ArrayList<>();
            for (MigrationTask task : tasks) {
                taskIds.add(task.getId());
            }
            shardCkptMapper.delete(new LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                    .in(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskIds));
            taskMapper.delete(new LambdaQueryWrapper<MigrationTask>()
                    .eq(MigrationTask::getProjectId, id));
        }
        projectMapper.deleteById(id);
        return Result.success("删除成功，已同时移除 " + tasks.size() + " 个非活动任务及其断点");
    }

    @ApiOperation("查询项目下的任务列表（支持分页与状态筛选）")
    @GetMapping("/{projectId}/tasks")
    public Result<?> taskList(@PathVariable Long projectId,
                              @RequestParam(defaultValue = "1") Integer page,
                              @RequestParam(defaultValue = "20") Integer size,
                              @RequestParam(defaultValue = "all") String statusGroup) {
        Page<MigrationTask> pageParam = new Page<>(page, size);
        LambdaQueryWrapper<MigrationTask> wrapper = new LambdaQueryWrapper<MigrationTask>()
                .eq(MigrationTask::getProjectId, projectId);

        // 状态筛选：all=全部 / unfinished=未完成(待执行/排队中/运行中/失败/已暂停/取消中/已取消) / completed=已完成
        // 也兼容直接传具体状态码（如 statusGroup=4 仅看失败任务）
        switch (statusGroup) {
            case "unfinished":
                wrapper.in(MigrationTask::getStatus, 1, 2, 4, 5, 6, 7, 8);
                break;
            case "completed":
                wrapper.eq(MigrationTask::getStatus, 3);
                break;
            case "all":
                break;
            default:
                if (statusGroup.matches("\\d+")) {
                    wrapper.eq(MigrationTask::getStatus, Integer.parseInt(statusGroup));
                }
                break;
        }

        // 按状态优先级排序（在 SQL 层实现，保证分页数据绝对准确）：
        // 运行中(2) > 取消中(8) > 排队中(7) > 失败(4) > 待执行(1) > 已暂停(5) > 已取消(6) > 已完成(3)，
        // 同状态任务按 ID 正序
        wrapper.last("ORDER BY CASE status "
                + "WHEN 2 THEN 0 WHEN 8 THEN 1 WHEN 7 THEN 2 WHEN 4 THEN 3 WHEN 1 THEN 4 "
                + "WHEN 5 THEN 5 WHEN 6 THEN 6 WHEN 3 THEN 7 ELSE 8 END ASC, id ASC");

        Page<MigrationTask> result = taskMapper.selectPage(pageParam, wrapper);
        return Result.success(result);
    }

    @ApiOperation("预览目标DDL")
    @PostMapping("/preview-ddl")
    public Result<?> previewDDL(@RequestBody Map<String, Object> params) {
        if (params == null || params.get("sourceId") == null || params.get("tableName") == null) {
            return Result.localizedFail(400, "sourceId 和 tableName 不能为空", "preview.source.required");
        }

        Long sourceId;
        try {
            sourceId = Long.valueOf(params.get("sourceId").toString());
        } catch (NumberFormatException e) {
            return Result.localizedFail(400, "sourceId 格式不正确", "preview.sourceId.invalid");
        }
        String tableName = params.get("tableName").toString().trim();
        if (tableName.isEmpty()) {
            return Result.localizedFail(400, "tableName 不能为空", "preview.table.required");
        }
        String sourceSchema = stringParam(params, "sourceSchema", stringParam(params, "schema", ""));
        String destSchema = stringParam(params, "destSchema", "");
        String destTable = stringParam(params, "destTable", tableName);

        DataSource ds = dataSourceMapper.selectById(sourceId);
        if (ds == null) {
            return Result.localizedFail(404, "数据源不存在", "error.source.notFound");
        }

        String destDbType = stringParam(params, "destDbType", "");
        if (params.get("destSourceId") != null) {
            try {
                Long destSourceId = Long.valueOf(params.get("destSourceId").toString());
                DataSource destDataSource = dataSourceMapper.selectById(destSourceId);
                if (destDataSource == null) {
                    return Result.localizedFail(404, "目标数据源不存在", "preview.destination.notFound");
                }
                destDbType = destDataSource.getDbType();
            } catch (NumberFormatException e) {
                return Result.localizedFail(400, "destSourceId 格式不正确", "preview.destinationId.invalid");
            }
        }
        if (destDbType == null || destDbType.trim().isEmpty()) {
            return Result.localizedFail(400, "destSourceId 或 destDbType 不能为空",
                    "preview.destination.required");
        }
        destDbType = destDbType.trim().toUpperCase(Locale.ROOT);
        if (!ddlGeneratorFactory.isSupported(destDbType)) {
            return Result.localizedFail(422, "当前不支持生成 " + destDbType + " 目标库 DDL",
                    "preview.destination.unsupported", destDbType);
        }

        try (Connection conn = jdbcConnectionFactory.getConnection(ds)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
            TableMeta sourceTable = extractor.extractFullTable(conn, sourceSchema, tableName);
            if (sourceTable == null || sourceTable.getColumns() == null || sourceTable.getColumns().isEmpty()) {
                return Result.localizedFail(404, "源表不存在或没有列定义", "preview.sourceTable.notFound");
            }

            TargetTablePlanner.Plan plan = targetTablePlanner.plan(
                    ds.getDbType(), destDbType, sourceTable, destSchema, destTable);
            DDLGenerator generator = ddlGeneratorFactory.getGenerator(destDbType);
            return Result.success(generator.generateCreateTable(plan.getTargetTable()));
        } catch (TargetTablePlanner.PlanningException e) {
            log.warn("DDL预览无法生成: sourceId={}, schema={}, table={}, reason={}",
                    sourceId, sourceSchema, tableName, e.getMessage());
            return Result.localizedFail(422, e.getMessage(), e.getMessageKey(), e.getMessageArgs());
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.warn("DDL预览无法生成: sourceId={}, schema={}, table={}, reason={}",
                    sourceId, sourceSchema, tableName, e.getMessage());
            return Result.localizedFail(422, "无法生成安全的目标表结构", "preview.mapping.failed");
        } catch (Exception e) {
            log.error("DDL预览失败", e);
            return Result.localizedFail(500, "DDL预览失败，请检查数据源连接与表信息", "preview.failed");
        }
    }

    private String stringParam(Map<String, Object> params, String key, String defaultValue) {
        Object value = params.get(key);
        return value == null ? defaultValue : value.toString().trim();
    }

    // ==================== v3.24 补齐/修复能力 ====================

    private static final Set<String> ORACLE_SYSTEM_SCHEMAS = new HashSet<>(Arrays.asList(
            "SYS", "SYSTEM", "SYSMAN", "DBSNMP", "OUTLN", "MDSYS", "ORDSYS", "CTXSYS", "XDB", "WMSYS",
            "APPQOSSYS", "OJVMSYS", "DVSYS", "AUDSYS", "GSMADMIN_INTERNAL", "DIP", "LBACSYS", "OLAPSYS",
            "SI_INFORMTN_SCHEMA", "MGMT_VIEW", "ORACLE_OCM", "SYSBACKUP", "SYSDG", "SYSKM", "ANONYMOUS", "XS$NULL"));

    @ApiOperation("补齐缺失任务（v3.24：按源库表全集比对已存在任务，为缺失表自动创建任务，并逐表探测真实时间列）")
    @PostMapping("/{projectId}/fill-tasks")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result<?> fillMissingTasks(@PathVariable Long projectId) {
        MigrationProject observedProject = projectMapper.selectById(projectId);
        if (observedProject == null) {
            return Result.fail(404, "项目不存在");
        }
        DataSource observedDestination = dataSourceMapper.selectById(observedProject.getDestSourceId());
        if (observedDestination == null) {
            return Result.localizedFail(404, "目标数据源不存在",
                    "project.task.destinationSourceMissing");
        }
        try (DestinationIdentityGuard.Lease destinationLease =
                     DestinationIdentityGuard.acquire(observedDestination)) {
            destinationLease.releaseAfterTransaction();
            MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
            if (project == null) {
                return Result.fail(404, "项目不存在");
            }
            DataSource destDs = dataSourceMapper.selectById(project.getDestSourceId());
            if (destDs == null) {
                return Result.localizedFail(404, "目标数据源不存在",
                        "project.task.destinationSourceMissing");
            }
            if (!Objects.equals(observedProject.getDestSourceId(), project.getDestSourceId())
                    || !DestinationIdentityGuard.isSameTarget(observedDestination, destDs)) {
                return Result.localizedFail(409, "项目目标数据源在创建任务期间发生变化，请重试",
                        "project.task.destinationChanged");
            }
            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            if (srcDs == null) {
                return Result.fail(404, "源数据源不存在");
            }
            DestinationScope destinationScope = loadDestinationScope(project, destDs);
            List<MigrationTask> existingTasks = new ArrayList<>();
            for (MigrationTask task : destinationScope.tasks) {
                if (task != null && projectId.equals(task.getProjectId())) {
                    existingTasks.add(task);
                }
            }

        // 已存在任务：以 srcSchema.srcTable 为键比对
        Set<String> existing = new HashSet<>();
        for (MigrationTask t : existingTasks) {
            existing.add(taskKey(t.getSrcSchema(), t.getSrcTable()));
        }
        Map<Long, String> defaultNamespaces = new HashMap<>();
        String defaultNamespace = resolveDefaultTargetNamespace(project, destDs, defaultNamespaces);
        if (defaultNamespace == null) {
            return Result.localizedFail(422, "无法确定目标库默认 Schema 或数据库名",
                    "project.task.destinationNamespaceRequired");
        }
        Set<String> occupiedTargets = collectOccupiedTargets(destinationScope, defaultNamespaces);

        // 源库表全集（口径与 /sources/{id}/tables 一致）
        List<TableMeta> allTables;
        try (Connection conn = jdbcConnectionFactory.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            allTables = loadSourceTables(project, conn, extractor, srcDs);
        } catch (Exception e) {
            log.error("补齐任务：获取源库表集失败: projectId={}", projectId, e);
            return Result.fail(500, "获取源库表集失败，请检查数据源连接");
        }

        List<TableMeta> missingTables = new ArrayList<>();
        for (TableMeta tableMeta : allTables) {
            String schema = tableMeta.getSchemaName() != null ? tableMeta.getSchemaName() : "";
            String table = tableMeta.getTableName();
            if (existing.contains(taskKey(schema, table))) {
                continue;
            }
            if (!occupiedTargets.add(normalizedTargetKey(defaultNamespace, table))) {
                String displayName = targetDisplayName(defaultNamespace, table);
                return Result.localizedFail(409, "目标表已被其他迁移任务使用: " + displayName,
                        "project.task.destinationConflict", displayName);
            }
            missingTables.add(tableMeta);
        }

        int migrateMode = 3; // 结构+数据（与向导默认一致）
        List<MigrationTask> created = new ArrayList<>();
        try (Connection conn = jdbcConnectionFactory.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            for (TableMeta tm : missingTables) {
                String schema = tm.getSchemaName() != null ? tm.getSchemaName() : "";
                String table = tm.getTableName();
                MigrationTask task = new MigrationTask();
                task.setProjectId(projectId);
                task.setSrcSchema(schema);
                task.setSrcTable(table);
                task.setDestSchema(defaultNamespace);
                task.setDestTable(table);
                task.setMigrateMode(migrateMode);
                task.setBatchSize(defaultBatchSize);
                // 自动探测真实时间列首列（范围留空=相当于整表，列名正确避免 ORA-00904）
                task.setTimeField(TimeFieldResolver.resolveTimeField(conn, extractor, schema, table, null));
                task.setStatus(1);
                taskMapper.insert(task);
                created.add(task);
            }
        } catch (Exception e) {
            log.error("补齐任务：创建缺失任务失败: projectId={}", projectId, e);
            return Result.fail(500, "创建缺失任务失败，请检查项目配置与源库连接");
        }

        Map<String, Object> result = new HashMap<>();
        result.put("sourceTableCount", allTables.size());
        result.put("existingTaskCount", existing.size());
        result.put("createdCount", created.size());
        result.put("created", created);
        return Result.success(result);
        } catch (DestinationNamespaceException e) {
            return Result.localizedFail(422, "无法确定目标库默认 Schema 或数据库名",
                    "project.task.destinationNamespaceRequired");
        }
    }

    @ApiOperation("批量修复时间列（v3.24：逐表校验任务 timeField 是否真实存在，自动纠正为真实时间列首列，无则清空回整表）")
    @PostMapping("/{projectId}/fix-time-fields")
    @Transactional
    public Result<?> fixTimeFields(@PathVariable Long projectId) {
        MigrationProject project = projectMapper.selectActiveByIdForUpdate(projectId);
        if (project == null) {
            return Result.fail(404, "项目不存在");
        }
        DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
        if (srcDs == null) {
            return Result.fail(404, "源数据源不存在");
        }
        List<MigrationTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                .eq(MigrationTask::getProjectId, projectId));
        List<Map<String, Object>> changed = new ArrayList<>();
        try (Connection conn = jdbcConnectionFactory.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            for (MigrationTask t : tasks) {
                String preferred = t.getTimeField();
                // 未配置时间字段=整表迁移，无需修复
                if (preferred == null || preferred.trim().isEmpty()) {
                    continue;
                }
                String resolved;
                try {
                    resolved = TimeFieldResolver.resolveTimeField(conn, extractor,
                            t.getSrcSchema(), t.getSrcTable(), preferred);
                } catch (Exception e) {
                    log.warn("修复时间列校验失败，保留原值: {}.{} - {}",
                            t.getSrcSchema(), t.getSrcTable(), e.getMessage());
                    continue;
                }
                if (Objects.equals(resolved, preferred)) {
                    continue;
                }
                int updated;
                if (resolved == null) {
                    // 源表无时间列：清空字段与时间范围（回整表迁移），避免界面残留无效时间范围
                    updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, t.getId())
                            .in(MigrationTask::getStatus, 1, 4, 5)
                            .set(MigrationTask::getTimeField, null)
                            .set(MigrationTask::getTimeStart, null)
                            .set(MigrationTask::getTimeEnd, null));
                } else {
                    updated = taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, t.getId())
                            .in(MigrationTask::getStatus, 1, 4, 5)
                            .set(MigrationTask::getTimeField, resolved));
                }
                if (updated != 1) {
                    log.info("跳过状态已变化的任务时间列修复: taskId={}", t.getId());
                    continue;
                }
                Map<String, Object> m = new HashMap<>();
                m.put("taskId", t.getId());
                m.put("srcTable", t.getSrcTable());
                m.put("srcSchema", t.getSrcSchema());
                m.put("oldTimeField", preferred);
                m.put("newTimeField", resolved);
                changed.add(m);
            }
        } catch (Exception e) {
            log.error("批量修复时间列失败: projectId={}", projectId, e);
            return Result.fail(500, "修复时间列失败，请检查数据源连接");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("checked", tasks.size());
        result.put("changedCount", changed.size());
        result.put("changed", changed);
        return Result.success(result);
    }

    /** 源表时间列校验 + 自动纠正：字段非法/源表不存在 → 清空；合法但非真实 → 纠正为首个真实时间列；无法校验 → 保留原值 */
    private String resolveTimeField(Connection srcConn, MetadataExtractor extractor,
                                    String schema, String table, String preferred, String hintTable) {
        if (preferred == null || preferred.trim().isEmpty()) {
            return null;
        }
        String p = preferred.trim();
        if (!p.matches("[A-Za-z0-9_$]+")) {
            log.warn("时间字段名非法，清除: {}.{}.{}", schema, table, p);
            return null;
        }
        if (srcConn == null || extractor == null) {
            return p; // 无法连接源库，保留原配置
        }
        try {
            return TimeFieldResolver.resolveTimeField(srcConn, extractor, schema, table, p);
        } catch (Exception e) {
            log.warn("时间列校验失败，保留原值: {}.{} - {}", schema, table, e.getMessage());
            return p;
        }
    }

    /** 按项目配置确定源库待迁移 schema 集，并采集其全部业务表（与 /sources/{id}/tables 口径一致） */
    private List<TableMeta> loadSourceTables(MigrationProject project, Connection conn,
                                             MetadataExtractor extractor, DataSource srcDs) throws Exception {
        Set<String> schemas = new LinkedHashSet<>();
        if (project.getSrcSchema() != null && !project.getSrcSchema().trim().isEmpty()) {
            for (String s : project.getSrcSchema().split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) {
                    schemas.add(t);
                }
            }
        } else if ("ORACLE".equalsIgnoreCase(srcDs.getDbType())) {
            try (ResultSet rs = conn.getMetaData().getSchemas()) {
                while (rs.next()) {
                    String sn = rs.getString("TABLE_SCHEM");
                    if (sn != null && !sn.trim().isEmpty() && !isSystemSchema(sn)
                            && !ORACLE_SYSTEM_SCHEMAS.contains(sn.toUpperCase())) {
                        schemas.add(sn);
                    }
                }
            }
        } else {
            try (ResultSet rs = conn.getMetaData().getSchemas()) {
                while (rs.next()) {
                    String sn = rs.getString("TABLE_SCHEM");
                    if (sn != null && !sn.trim().isEmpty() && !isSystemSchema(sn)) {
                        schemas.add(sn);
                    }
                }
            }
        }
        List<TableMeta> tables = new ArrayList<>();
        for (String s : schemas) {
            tables.addAll(extractor.extractTables(conn, s));
        }
        return tables;
    }

    private boolean isSystemSchema(String schema) {
        if (schema == null) return false;
        String lower = schema.toLowerCase();
        return lower.equals("pg_catalog") || lower.equals("information_schema")
                || lower.startsWith("pg_toast") || lower.startsWith("pg_temp")
                || lower.equals("sys") || lower.equals("sys_catalog")
                || lower.equals("performance_schema");
    }

    private String taskKey(String schema, String table) {
        return (schema == null ? "" : schema) + "." + (table == null ? "" : table);
    }

    private String firstSchema(String schemas) {
        if (schemas == null || schemas.trim().isEmpty()) return "";
        for (String s : schemas.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }
}
