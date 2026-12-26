package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.common.security.ProjectViewPolicy;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.CheckpointManager;
import com.sqlmanager.engine.migration.MigrationMode;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.engine.validation.ValidationScopeException;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationShardCkptMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.TargetTablePlanner;
import com.sqlmanager.service.MigrationDestinationPlanner;
import com.sqlmanager.service.MigrationScopeValidator;
import com.sqlmanager.service.validation.ValidationRepairGuard;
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

    @Autowired
    private ValidationRepairGuard repairGuard;

    @Autowired
    private com.sqlmanager.service.ProjectMemberService projectMemberService;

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
        // EXP-15A: a non-ADMIN caller only lists projects where an active membership row exists.
        Long listingUser = ProjectViewPolicy.userId();
        String listingRole = ProjectViewPolicy.globalRole();
        if (listingUser != null && listingRole != null && !"ADMIN".equals(listingRole)) {
            wrapper.inSql(MigrationProject::getId,
                    "SELECT project_id FROM t_project_member WHERE user_id=" + listingUser + " AND deleted=0");
        }
        if (name != null && !name.isEmpty()) {
            wrapper.like(MigrationProject::getName, name);
        }
        wrapper.orderByDesc(MigrationProject::getCreateTime);
        Page<MigrationProject> result = projectMapper.selectPage(pageObj, wrapper);

        // 分页和权限过滤后再汇总，空页不发任务查询。
        Map<Long, Map<Integer, Integer>> countsByProject = new HashMap<>();
        if (!result.getRecords().isEmpty()) {
            List<Long> projectIds = new ArrayList<>();
            for (MigrationProject project : result.getRecords()) projectIds.add(project.getId());
            for (MigrationTaskMapper.StatusCount group : taskMapper.countByProjectAndStatus(projectIds)) {
                countsByProject.computeIfAbsent(group.getProjectId(), id -> new HashMap<>())
                        .put(group.getStatus(), group.getTaskCount());
            }
        }
        java.util.List<java.util.Map<String, Object>> records = new java.util.ArrayList<>();
        // EXP-15A: a global VIEWER never receives source ids or schema names, only the summary.
        boolean minimalList = "VIEWER".equals(ProjectViewPolicy.globalRole());
        for (MigrationProject p : result.getRecords()) {
            java.util.Map<String, Object> record = new java.util.HashMap<>();
            record.put("id", p.getId());
            record.put("name", p.getName());
            if (!minimalList) {
                record.put("srcSourceId", p.getSrcSourceId());
                record.put("destSourceId", p.getDestSourceId());
                record.put("srcSchema", p.getSrcSchema());
                record.put("destSchema", p.getDestSchema());
            }
            record.put("status", p.getStatus());
            record.put("conflictStrategy", p.getConflictStrategy());
            record.put("createTableStrategy", p.getCreateTableStrategy());
            record.put("description", p.getDescription());
            record.put("createBy", p.getCreateBy());
            record.put("createTime", p.getCreateTime());
            record.put("updateTime", p.getUpdateTime());

            Map<Integer, Integer> counts = countsByProject.getOrDefault(p.getId(), Collections.emptyMap());
            // 暂停、已取消及其他未单列的状态仍计入总数。
            record.put("taskTotal", counts.values().stream().mapToInt(Integer::intValue).sum());
            record.put("taskFailed", counts.getOrDefault(4, 0));
            record.put("taskRunning", counts.getOrDefault(2, 0));
            record.put("taskCompleted", counts.getOrDefault(3, 0));
            record.put("taskPending", counts.getOrDefault(1, 0));
            record.put("taskQueued", counts.getOrDefault(7, 0));
            record.put("taskCancelling", counts.getOrDefault(8, 0));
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
    public Result<?> detail(@PathVariable Long id) {
        MigrationProject project = projectMapper.selectById(id);
        if (project == null) return Result.localizedFail(404, "项目不存在或无权访问", "project.notFound");
        // EXP-15A: a VIEWER member never receives source ids, schema names or diagnostics.
        return Result.success(ProjectViewPolicy.minimalView()
                ? ProjectViewPolicy.projectSummary(project) : project);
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
        DataSource destination = Objects.equals(first.getId(), project.getDestSourceId()) ? first : second;
        try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(destination)) {
            if (lease == null) return Result.localizedFail(409, "目标正在处理其它操作，请稍后重试", "validation.targetBusy");
            lease.releaseAfterTransaction();
            repairGuard.assertDataSourceSafe(project.getDestSourceId());
            project.setCreateBy(userId);
            project.setStatus(1);
            projectMapper.insert(project);
            // EXP-15A: the creator becomes the initial OWNER in the same transaction.
            projectMemberService.insertInitialOwner(project.getId(), userId, project.getCreateTime(), project.getUpdateTime());
            return Result.success(project);
        }
    }

    @ApiOperation("修改迁移项目（名称/备注/建表策略/冲突策略）")
    @PutMapping("/{id}")
    @Transactional
    public Result<?> update(@PathVariable Long id, @RequestBody MigrationProject body) {
        MigrationProject existing = projectMapper.selectById(id);
        if (existing == null) {
            return Result.fail(404, "项目不存在");
        }
        DataSource destination = dataSourceMapper.selectById(existing.getDestSourceId());
        try (DestinationIdentityGuard.Lease lease = destination == null ? null : DestinationIdentityGuard.acquire(destination)) {
        if (lease != null) lease.releaseAfterTransaction();
        repairGuard.assertProjectSafe(id);
        if (projectMapper.selectActiveByIdForUpdate(id) == null) return Result.fail(404, "项目不存在");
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
            repairGuard.assertProjectSafe(projectId);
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
        List<MigrationTask> created = new ArrayList<>();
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
            // Validate every task before connecting to the source. Only the legacy batch size accepts strings.
            MigrationTask task = new MigrationTask();
            try {
                int size = Integer.parseInt(Objects.toString(taskMap.getOrDefault("batchSize", defaultBatchSize)));
                Object interval = taskMap.getOrDefault("batchIntervalMs", 0);
                if (size < 1 || size > 1000000 || !(interval instanceof Number)) {
                    throw new IllegalArgumentException();
                }
                int millis = Integer.parseInt(interval.toString());
                if (millis < 0) throw new IllegalArgumentException();
                task.setBatchSize(size);
                task.setBatchIntervalMs(millis);
            } catch (IllegalArgumentException invalid) {
                return Result.localizedFail(400, "批次大小须为 1–1000000 的整数，批次间隔须为 0–2147483647 的整数（毫秒）",
                        "m3.invalidConfiguration");
            }
            created.add(task);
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

        // Validate the entire batch before the first insert. Never silently discard a
        // requested range, and never enable WHERE on legacy ROWID paths that may omit it.
        List<String> whereConditions = new ArrayList<>();
        DataSource filterSource = null;
        for (Map<String, Object> taskMap : taskList) {
            Object rawFilter = taskMap.get("whereCondition");
            if (rawFilter != null && !(rawFilter instanceof String)) {
                return Result.localizedFail(400, "过滤条件必须是最长 1024 字符的字符串", "project.task.filterInvalid");
            }
            String filter = trimToNull((String) rawFilter);
            if (filter != null && filter.length() > 1024) {
                return Result.localizedFail(400, "过滤条件必须是最长 1024 字符的字符串", "project.task.filterInvalid");
            }
            if (filter != null) {
                if (filterSource == null) filterSource = dataSourceMapper.selectById(project.getSrcSourceId());
                if (filterSource == null || filterSource.getDbType() == null
                        || !metadataExtractorFactory.isSupported(filterSource.getDbType())) {
                    return Result.localizedFail(422, "当前源库或过滤表达式不支持可靠的范围迁移", "project.task.filterUnsupported");
                }
                MigrationTask scope = new MigrationTask();
                scope.setWhereCondition(filter);
                try { ValidationQueryScope.sourcePredicate(scope, filterSource.getDbType()); }
                catch (ValidationScopeException unsupported) {
                    return Result.localizedFail(422, "当前源库或过滤表达式不支持可靠的范围迁移", "project.task.filterUnsupported");
                }
            }
            whereConditions.add(filter);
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
        DataSource srcDs = filterSource != null ? filterSource : dataSourceMapper.selectById(project.getSrcSourceId());
        if (srcDs == null) return Result.localizedFail(404, "源数据源不存在", "m3.sourceMissing");
        // The whole batch is checked before its first insert. Metadata failure cannot
        // replace a time column, discard a boundary, or widen the saved source scope.
        try (Connection srcConn = jdbcConnectionFactory.getConnection(srcDs)) {
            if (srcConn == null) throw new java.sql.SQLException("Source connection unavailable");
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            for (int taskIndex = 0; taskIndex < taskList.size(); taskIndex++) {
                Map<String, Object> taskMap = taskList.get(taskIndex);
                MigrationTask task = created.get(taskIndex);
                task.setProjectId(projectId);
                String srcSchema = Objects.toString(taskMap.get("srcSchema"), "").trim();
                String srcTable = sourceTables.get(taskIndex);
                task.setSrcSchema(srcSchema);
                task.setSrcTable(srcTable);
                task.setDestSchema(destinationSchemas.get(taskIndex));
                task.setDestTable(destinationTables.get(taskIndex));
                task.setMigrateMode(migrationModes.get(taskIndex));
                task.setWhereCondition(whereConditions.get(taskIndex));
                task.setTimeStart(scopeString(taskMap, "timeStart"));
                task.setTimeEnd(scopeString(taskMap, "timeEnd"));
                task.setTimeField(scopeString(taskMap, "timeField"));
                MigrationScopeValidator.validate(task, extractor.extractFullTable(srcConn, srcSchema, srcTable), srcDs.getDbType());
                task.setStatus(1); // 待执行
            }
        } catch (IllegalArgumentException | ValidationScopeException invalid) {
            return Result.localizedFail(422, "源表或过滤/时间范围无效，任务未创建", "m3.invalidScope");
        } catch (Exception unavailable) {
            return Result.localizedFail(503, "无法确认源表与时间范围，任务未创建，请检查连接后重试", "m3.connectionFailed");
        }
            for (MigrationTask task : created) {
                if (taskMapper.insert(task) != 1) throw new IllegalStateException("Task insertion not confirmed");
            }
            return Result.success(created);
        } catch (DestinationNamespaceException e) {
            return Result.localizedFail(422, "无法确定目标库默认 Schema 或数据库名",
                    "project.task.destinationNamespaceRequired");
        }
    }

    private static String normalizedTargetKey(String schema, String table) {
        return MigrationDestinationPlanner.key(schema, table);
    }

    private static String scopeString(Map<String, Object> task, String field) {
        Object value = task.get(field);
        if (value != null && !(value instanceof String)) throw new IllegalArgumentException("Invalid scope field");
        return trimToNull((String) value);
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
        MigrationProject observed = projectMapper.selectById(id);
        if (observed == null) return Result.fail(404, "项目不存在");
        DataSource destination = dataSourceMapper.selectById(observed.getDestSourceId());
        try (DestinationIdentityGuard.Lease lease = destination == null ? null : DestinationIdentityGuard.acquire(destination)) {
        if (lease != null) lease.releaseAfterTransaction();
        repairGuard.assertProjectSafe(id);
        // Destination identity precedes the project row, matching task/constraint
        // scheduling so deletion cannot race a constraint retry performing DDL.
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

        if (tasks.stream().anyMatch(task -> CheckpointManager.hasUnresolvedFailureCode(task.getFailureCode()))) {
            return Result.fail(409, "项目存在提交结果未确认的任务，请先人工核对；不能删除提交证据");
        }
        if (!tasks.isEmpty()) {
            List<Long> taskIds = new ArrayList<>();
            for (MigrationTask task : tasks) {
                taskIds.add(task.getId());
            }
            Long pendingCommits = shardCkptMapper.selectCount(
                    new LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                            .in(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskIds)
                            .eq(com.sqlmanager.entity.MigrationShardCkpt::getStatus, 3));
            if (pendingCommits == null) {
                return Result.fail(503, "无法核对分片提交状态，项目未删除");
            }
            if (pendingCommits != 0L) {
                return Result.fail(409, "项目存在提交结果未确认的分片，请先人工核对；不能删除提交证据");
            }
            shardCkptMapper.delete(new LambdaQueryWrapper<com.sqlmanager.entity.MigrationShardCkpt>()
                    .in(com.sqlmanager.entity.MigrationShardCkpt::getTaskId, taskIds));
            taskMapper.delete(new LambdaQueryWrapper<MigrationTask>()
                    .eq(MigrationTask::getProjectId, id));
        }
        projectMapper.deleteById(id);
        return Result.success("删除成功，已同时移除 " + tasks.size() + " 个非活动任务及其断点");
        }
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
        if (!ProjectViewPolicy.minimalView()) return Result.success(result);
        java.util.List<java.util.Map<String, Object>> records = new java.util.ArrayList<>();
        for (MigrationTask task : result.getRecords()) records.add(ProjectViewPolicy.taskSummary(task));
        java.util.Map<String, Object> minimal = new java.util.LinkedHashMap<>();
        minimal.put("records", records);
        minimal.put("total", result.getTotal());
        minimal.put("size", result.getSize());
        minimal.put("current", result.getCurrent());
        return Result.success(minimal);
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

    @ApiOperation("补齐缺失任务（沿用现有源 Schema 到目标 Schema 映射，完整校验后原子创建）")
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
            repairGuard.assertProjectSafe(projectId);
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
        Map<String, String> schemaTargets = new HashMap<>();
        for (MigrationTask t : existingTasks) {
            existing.add(taskKey(t.getSrcSchema(), t.getSrcTable()));
            String sourceSchema = Objects.toString(t.getSrcSchema(), "");
            String targetSchema = trimToNull(t.getDestSchema());
            if (targetSchema != null && schemaTargets.containsKey(sourceSchema)
                    && !targetSchema.equals(schemaTargets.get(sourceSchema))) {
                return Result.localizedFail(422, "同一源 Schema 存在多个目标映射，请使用创建向导显式配置新增表", "m3.invalidConfiguration");
            }
            if (targetSchema != null) schemaTargets.put(sourceSchema, targetSchema);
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
        Map<String, String> plannedTargets = new HashMap<>();
        for (TableMeta tableMeta : allTables) {
            String schema = tableMeta.getSchemaName() != null ? tableMeta.getSchemaName() : "";
            String table = tableMeta.getTableName();
            if (existing.contains(taskKey(schema, table))) {
                continue;
            }
            String targetSchema = schemaTargets.get(schema);
            if (targetSchema == null) {
                if (project.getDestSchema() != null && project.getDestSchema().contains(","))
                    return Result.localizedFail(422, "新增源 Schema 没有明确的目标映射，请使用创建向导配置", "m3.invalidConfiguration");
                targetSchema = defaultNamespace;
            }
            if (!occupiedTargets.add(normalizedTargetKey(targetSchema, table))) {
                String displayName = targetDisplayName(targetSchema, table);
                return Result.localizedFail(409, "目标表已被其他迁移任务使用: " + displayName,
                        "project.task.destinationConflict", displayName);
            }
            plannedTargets.put(taskKey(schema, table), targetSchema);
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
                task.setDestSchema(plannedTargets.get(taskKey(schema, table)));
                task.setDestTable(table);
                task.setMigrateMode(migrateMode);
                task.setBatchSize(defaultBatchSize);
                MigrationScopeValidator.validate(task, extractor.extractFullTable(conn, schema, table), srcDs.getDbType());
                task.setStatus(1);
                created.add(task);
            }
        } catch (Exception e) {
            log.error("补齐任务：创建缺失任务失败: projectId={}", projectId, e);
            return Result.fail(500, "创建缺失任务失败，请检查项目配置与源库连接");
        }
        for (MigrationTask task : created) {
            if (taskMapper.insert(task) != 1) throw new IllegalStateException("Task insertion not confirmed");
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

    @ApiOperation("批量核验时间列（不改写既有范围，失效列须显式调整任务配置）")
    @PostMapping("/{projectId}/fix-time-fields")
    @Transactional
    public Result<?> fixTimeFields(@PathVariable Long projectId) {
        MigrationProject observed = projectMapper.selectById(projectId);
        if (observed == null) return Result.fail(404, "项目不存在");
        DataSource destination = dataSourceMapper.selectById(observed.getDestSourceId());
        try (DestinationIdentityGuard.Lease lease = destination == null ? null : DestinationIdentityGuard.acquire(destination)) {
        if (lease != null) lease.releaseAfterTransaction();
        repairGuard.assertProjectSafe(projectId);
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
        try (Connection conn = jdbcConnectionFactory.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            for (MigrationTask t : tasks) {
                MigrationScopeValidator.validate(t, extractor.extractFullTable(conn, t.getSrcSchema(), t.getSrcTable()), srcDs.getDbType());
            }
        } catch (IllegalArgumentException | ValidationScopeException e) {
            return Result.localizedFail(422, "既有时间字段或范围已失效，请显式调整任务后重试", "m3.invalidConfiguration");
        } catch (Exception e) {
            log.error("批量核验时间列失败: projectId={}", projectId, e);
            return Result.fail(500, "核验时间列失败，请检查数据源连接");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("checked", tasks.size());
        result.put("changedCount", 0);
        result.put("changed", Collections.emptyList());
        return Result.success(result);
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
