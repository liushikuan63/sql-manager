package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.common.util.TimeFieldResolver;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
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
            record.put("taskTotal", total);
            record.put("taskFailed", failedCount);
            record.put("taskRunning", runningCount);
            record.put("taskCompleted", completedCount);
            record.put("taskPending", pendingCount);
            record.put("taskQueued", queuedCount);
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
    public Result<?> create(@RequestBody MigrationProject project,
                            @RequestAttribute("userId") Long userId) {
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
    public Result<?> batchCreateTasks(@PathVariable Long projectId,
                                      @RequestBody List<Map<String, Object>> taskList) {
        MigrationProject project = projectMapper.selectById(projectId);
        if (project == null) {
            return Result.fail(404, "项目不存在");
        }
        // v3.24 列存在性校验/自动纠正：打开一次源连接，逐表按时间列探测（TimeFieldResolver）纠正 timeField，
        // 避免「批量把不存在的时间字段（如 DRUNSTART）套到所有表」→ ORA-00904 全量失败；单表元数据失败则降级保留原始配置不阻断
        Connection srcConn = null;
        MetadataExtractor extractor = null;
        try {
            DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
            if (srcDs != null) {
                srcConn = JdbcUtil.getConnection(srcDs);
                extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            }
        } catch (Exception ex) {
            log.warn("打开源连接失败，跳过时间列校验（保留原始配置）: projectId={}, {}", projectId, ex.getMessage());
        }

        List<MigrationTask> created = new ArrayList<>();
        try {
            for (Map<String, Object> taskMap : taskList) {
                MigrationTask task = new MigrationTask();
                task.setProjectId(projectId);
                String srcSchema = taskMap.getOrDefault("srcSchema", "").toString();
                String srcTable = taskMap.get("srcTable").toString();
                task.setSrcSchema(srcSchema);
                task.setSrcTable(srcTable);
                task.setDestSchema(taskMap.getOrDefault("destSchema", "").toString());
                task.setDestTable(taskMap.getOrDefault("destTable", task.getSrcTable()).toString());
                task.setMigrateMode(Integer.parseInt(taskMap.getOrDefault("migrateMode", "3").toString()));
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
    }

    @ApiOperation("删除迁移项目")
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        projectMapper.deleteById(id);
        return Result.success("删除成功");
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

        // 状态筛选：all=全部 / unfinished=未完成(待执行/排队中/运行中/失败/已暂停/已取消) / completed=已完成
        // 也兼容直接传具体状态码（如 statusGroup=4 仅看失败任务）
        switch (statusGroup) {
            case "unfinished":
                wrapper.in(MigrationTask::getStatus, 1, 2, 4, 5, 6, 7);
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
        // 运行中(2) > 排队中(7) > 失败(4) > 待执行(1) > 已暂停(5) > 已取消(6) > 已完成(3)，
        // 同状态任务按 ID 正序
        wrapper.last("ORDER BY CASE status "
                + "WHEN 2 THEN 0 WHEN 7 THEN 1 WHEN 4 THEN 2 WHEN 1 THEN 3 "
                + "WHEN 5 THEN 4 WHEN 6 THEN 5 WHEN 3 THEN 6 ELSE 7 END ASC, id ASC");

        Page<MigrationTask> result = taskMapper.selectPage(pageParam, wrapper);
        return Result.success(result);
    }

    @ApiOperation("预览目标DDL")
    @PostMapping("/preview-ddl")
    public Result<?> previewDDL(@RequestBody Map<String, Object> params) {
        Long sourceId = Long.valueOf(params.get("sourceId").toString());
        String tableName = params.get("tableName").toString();
        String destDbType = params.get("destDbType").toString();
        String schema = params.getOrDefault("schema", "").toString();

        DataSource ds = dataSourceMapper.selectById(sourceId);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }

        try {
            Connection conn = JdbcUtil.getConnection(ds);
            DatabaseMetaData metaData = conn.getMetaData();

            // 提取表结构
            StringBuilder ddl = new StringBuilder();
            ddl.append("-- 目标数据库: ").append(destDbType).append("\n");
            ddl.append("-- 源表: ").append(tableName).append("\n\n");
            ddl.append("CREATE TABLE ").append(tableName).append(" (\n");

            List<String> columns = new ArrayList<>();
            List<String> primaryKeys = new ArrayList<>();

            try (ResultSet rs = metaData.getColumns(null, schema, tableName, "%")) {
                while (rs.next()) {
                    String colName = rs.getString("COLUMN_NAME");
                    String typeName = rs.getString("TYPE_NAME");
                    int colSize = rs.getInt("COLUMN_SIZE");
                    int nullable = rs.getInt("NULLABLE");
                    String mappedType = mapType(typeName, colSize, destDbType);
                    String colDef = "  " + colName + " " + mappedType;
                    if (nullable == DatabaseMetaData.columnNoNulls) {
                        colDef += " NOT NULL";
                    }
                    columns.add(colDef);
                }
            }

            try (ResultSet rs = metaData.getPrimaryKeys(null, schema, tableName)) {
                while (rs.next()) {
                    primaryKeys.add(rs.getString("COLUMN_NAME"));
                }
            }

            ddl.append(String.join(",\n", columns));
            if (!primaryKeys.isEmpty()) {
                ddl.append(",\n  PRIMARY KEY (").append(String.join(", ", primaryKeys)).append(")");
            }
            ddl.append("\n);");

            conn.close();
            return Result.success(ddl.toString());
        } catch (Exception e) {
            log.error("DDL预览失败", e);
            return Result.fail(500, "DDL预览失败: " + e.getMessage());
        }
    }

    /** 简易类型映射（实际应调用 TypeMappingEngine） */
    private String mapType(String srcType, int size, String destDbType) {
        String upper = srcType.toUpperCase();
        switch (destDbType.toUpperCase()) {
            case "MYSQL":
                if (upper.contains("VARCHAR") || upper.contains("CHAR")) return "VARCHAR(" + size + ")";
                if (upper.contains("INT") || upper.contains("NUMBER")) return "INT";
                if (upper.contains("TEXT") || upper.contains("CLOB")) return "TEXT";
                if (upper.contains("DATE")) return "DATETIME";
                if (upper.contains("BLOB")) return "LONGBLOB";
                return "VARCHAR(" + size + ")";
            case "POSTGRESQL": case "HIGHGO":
                if (upper.contains("VARCHAR") || upper.contains("CHAR")) return "VARCHAR(" + size + ")";
                if (upper.contains("INT")) return "INTEGER";
                if (upper.contains("NUMBER") || upper.contains("DECIMAL")) return "NUMERIC";
                if (upper.contains("TEXT") || upper.contains("CLOB")) return "TEXT";
                if (upper.contains("DATE")) return "TIMESTAMP";
                if (upper.contains("BLOB")) return "BYTEA";
                return "VARCHAR(" + size + ")";
            case "ORACLE":
                if (upper.contains("VARCHAR") || upper.contains("CHAR")) return "VARCHAR2(" + size + ")";
                if (upper.contains("INT") || upper.contains("NUMBER")) return "NUMBER(10)";
                if (upper.contains("TEXT") || upper.contains("CLOB")) return "CLOB";
                if (upper.contains("DATE")) return "DATE";
                if (upper.contains("BLOB")) return "BLOB";
                return "VARCHAR2(" + size + ")";
            default:
                return srcType;
        }
    }

    // ==================== v3.24 补齐/修复能力 ====================

    private static final Set<String> ORACLE_SYSTEM_SCHEMAS = new HashSet<>(Arrays.asList(
            "SYS", "SYSTEM", "SYSMAN", "DBSNMP", "OUTLN", "MDSYS", "ORDSYS", "CTXSYS", "XDB", "WMSYS",
            "APPQOSSYS", "OJVMSYS", "DVSYS", "AUDSYS", "GSMADMIN_INTERNAL", "DIP", "LBACSYS", "OLAPSYS",
            "SI_INFORMTN_SCHEMA", "MGMT_VIEW", "ORACLE_OCM", "SYSBACKUP", "SYSDG", "SYSKM", "ANONYMOUS", "XS$NULL"));

    @ApiOperation("补齐缺失任务（v3.24：按源库表全集比对已存在任务，为缺失表自动创建任务，并逐表探测真实时间列）")
    @PostMapping("/{projectId}/fill-tasks")
    public Result<?> fillMissingTasks(@PathVariable Long projectId) {
        MigrationProject project = projectMapper.selectById(projectId);
        if (project == null) {
            return Result.fail(404, "项目不存在");
        }
        DataSource srcDs = dataSourceMapper.selectById(project.getSrcSourceId());
        if (srcDs == null) {
            return Result.fail(404, "源数据源不存在");
        }

        // 已存在任务：以 srcSchema.srcTable 为键比对
        Set<String> existing = new HashSet<>();
        for (MigrationTask t : taskMapper.selectList(new LambdaQueryWrapper<MigrationTask>()
                .eq(MigrationTask::getProjectId, projectId))) {
            existing.add(taskKey(t.getSrcSchema(), t.getSrcTable()));
        }

        // 源库表全集（口径与 /sources/{id}/tables 一致）
        List<TableMeta> allTables;
        try (Connection conn = JdbcUtil.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            allTables = loadSourceTables(project, conn, extractor, srcDs);
        } catch (Exception e) {
            log.error("补齐任务：获取源库表集失败: projectId={}", projectId, e);
            return Result.fail(500, "获取源库表集失败: " + e.getMessage());
        }

        int migrateMode = 3; // 结构+数据（与向导默认一致）
        String destSchemaFirst = firstSchema(project.getDestSchema());
        List<MigrationTask> created = new ArrayList<>();
        try (Connection conn = JdbcUtil.getConnection(srcDs)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(srcDs.getDbType());
            for (TableMeta tm : allTables) {
                String schema = tm.getSchemaName() != null ? tm.getSchemaName() : "";
                String table = tm.getTableName();
                if (existing.contains(taskKey(schema, table))) {
                    continue;
                }
                MigrationTask task = new MigrationTask();
                task.setProjectId(projectId);
                task.setSrcSchema(schema);
                task.setSrcTable(table);
                task.setDestSchema(destSchemaFirst);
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
            return Result.fail(500, "创建缺失任务失败: " + e.getMessage());
        }

        Map<String, Object> result = new HashMap<>();
        result.put("sourceTableCount", allTables.size());
        result.put("existingTaskCount", existing.size());
        result.put("createdCount", created.size());
        result.put("created", created);
        return Result.success(result);
    }

    @ApiOperation("批量修复时间列（v3.24：逐表校验任务 timeField 是否真实存在，自动纠正为真实时间列首列，无则清空回整表）")
    @PostMapping("/{projectId}/fix-time-fields")
    public Result<?> fixTimeFields(@PathVariable Long projectId) {
        MigrationProject project = projectMapper.selectById(projectId);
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
        try (Connection conn = JdbcUtil.getConnection(srcDs)) {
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
                if (resolved == null) {
                    // 源表无时间列：清空字段与时间范围（回整表迁移），避免界面残留无效时间范围
                    taskMapper.update(null, new LambdaUpdateWrapper<MigrationTask>()
                            .eq(MigrationTask::getId, t.getId())
                            .set(MigrationTask::getTimeField, null)
                            .set(MigrationTask::getTimeStart, null)
                            .set(MigrationTask::getTimeEnd, null));
                } else {
                    MigrationTask upd = new MigrationTask();
                    upd.setId(t.getId());
                    upd.setTimeField(resolved);
                    taskMapper.updateById(upd);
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
            return Result.fail(500, "修复时间列失败: " + e.getMessage());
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
