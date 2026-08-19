package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationProject;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.mapper.MigrationTaskMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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

    @ApiOperation("分页查询项目列表")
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
        return Result.success(projectMapper.selectPage(pageObj, wrapper));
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

    @ApiOperation("批量创建任务（项目创建后为每张表生成任务）")
    @PostMapping("/{projectId}/tasks")
    public Result<?> batchCreateTasks(@PathVariable Long projectId,
                                      @RequestBody List<Map<String, Object>> taskList) {
        MigrationProject project = projectMapper.selectById(projectId);
        if (project == null) {
            return Result.fail(404, "项目不存在");
        }
        List<MigrationTask> created = new ArrayList<>();
        for (Map<String, Object> taskMap : taskList) {
            MigrationTask task = new MigrationTask();
            task.setProjectId(projectId);
            task.setSrcSchema(taskMap.getOrDefault("srcSchema", "").toString());
            task.setSrcTable(taskMap.get("srcTable").toString());
            task.setDestSchema(taskMap.getOrDefault("destSchema", "").toString());
            task.setDestTable(taskMap.getOrDefault("destTable", task.getSrcTable()).toString());
            task.setMigrateMode(Integer.parseInt(taskMap.getOrDefault("migrateMode", "3").toString()));
            task.setBatchSize(Integer.parseInt(taskMap.getOrDefault("batchSize", "10000").toString()));
            task.setStatus(1); // 待执行
            taskMapper.insert(task);
            created.add(task);
        }
        return Result.success(created);
    }

    @ApiOperation("删除迁移项目")
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        projectMapper.deleteById(id);
        return Result.success("删除成功");
    }

    @ApiOperation("查询项目下的任务列表")
    @GetMapping("/{projectId}/tasks")
    public Result<List<MigrationTask>> taskList(@PathVariable Long projectId) {
        List<MigrationTask> tasks = taskMapper.selectList(
                new LambdaQueryWrapper<MigrationTask>()
                        .eq(MigrationTask::getProjectId, projectId)
                        .orderByAsc(MigrationTask::getId));
        return Result.success(tasks);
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
}
