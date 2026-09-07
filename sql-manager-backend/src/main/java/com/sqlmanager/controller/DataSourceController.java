package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 数据源管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/sources")
@Api(tags = "数据源管理")
public class DataSourceController {

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private MetadataExtractorFactory metadataExtractorFactory;

    /** Oracle 系统 schema 名单（v3.8：未指定 schema 时全库枚举需过滤，避免把 SYS/SYSTEM 等系统表纳入候选） */
    private static final Set<String> ORACLE_SYSTEM_SCHEMAS = new HashSet<>(Arrays.asList(
            "SYS", "SYSTEM", "SYSMAN", "DBSNMP", "OUTLN", "MDSYS", "ORDSYS", "CTXSYS", "XDB", "WMSYS",
            "APPQOSSYS", "OJVMSYS", "DVSYS", "AUDSYS", "GSMADMIN_INTERNAL", "DIP", "LBACSYS", "OLAPSYS",
            "SI_INFORMTN_SCHEMA", "MGMT_VIEW", "ORACLE_OCM", "SYSBACKUP", "SYSDG", "SYSKM", "ANONYMOUS", "XS$NULL"));

    @ApiOperation("分页查询数据源")
    @GetMapping
    public Result<?> list(@RequestParam(required = false) String name,
                          @RequestParam(required = false) String dbType,
                          @RequestParam(defaultValue = "1") Integer page,
                          @RequestParam(defaultValue = "10") Integer size) {
        Page<DataSource> pageObj = new Page<>(page, size);
        LambdaQueryWrapper<DataSource> wrapper = new LambdaQueryWrapper<>();
        if (name != null && !name.isEmpty()) {
            wrapper.like(DataSource::getName, name);
        }
        if (dbType != null && !dbType.isEmpty()) {
            wrapper.eq(DataSource::getDbType, dbType);
        }
        wrapper.orderByDesc(DataSource::getCreateTime);
        Page<DataSource> result = dataSourceMapper.selectPage(pageObj, wrapper);
        // 密码脱敏
        result.getRecords().forEach(ds -> ds.setPassword("******"));
        return Result.success(result);
    }

    @ApiOperation("获取数据源详情")
    @GetMapping("/{id}")
    public Result<DataSource> detail(@PathVariable Long id) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds != null) {
            ds.setPassword("******");
        }
        return Result.success(ds);
    }

    @ApiOperation("新增数据源")
    @PostMapping
    public Result<?> create(@RequestBody DataSource dataSource,
                            @RequestAttribute("userId") Long userId) {
        dataSource.setCreateBy(userId);
        dataSourceMapper.insert(dataSource);
        return Result.success("创建成功");
    }

    @ApiOperation("更新数据源")
    @PutMapping("/{id}")
    public Result<?> update(@PathVariable Long id, @RequestBody DataSource dataSource) {
        dataSource.setId(id);
        // 如果密码为空或脱敏值 "******"，则保留原密码不更新
        String pwd = dataSource.getPassword();
        if (pwd == null || pwd.isEmpty() || "******".equals(pwd)) {
            DataSource existing = dataSourceMapper.selectById(id);
            if (existing != null) {
                dataSource.setPassword(existing.getPassword());
            }
        }
        dataSourceMapper.updateById(dataSource);
        return Result.success("更新成功");
    }

    @ApiOperation("删除数据源")
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        dataSourceMapper.deleteById(id);
        return Result.success("删除成功");
    }

    @ApiOperation("获取指定表的时间类型字段列表（v3.23：按时间迁移配置的下拉候选）")
    @GetMapping("/{id}/time-fields")
    public Result<List<String>> getTimeFields(@PathVariable Long id,
                                              @RequestParam String schema,
                                              @RequestParam String table) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }
        List<String> timeFields = new ArrayList<>();
        java.sql.Connection conn = null;
        try {
            String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
            Class.forName(getDriverClass(ds.getDbType()));
            conn = java.sql.DriverManager.getConnection(url, ds.getUsername(), ds.getPassword());
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
            for (ColumnMeta col : extractor.extractColumns(conn, schema, table)) {
                if (isTimeLikeColumn(col)) {
                    timeFields.add(col.getColumnName());
                }
            }
            return Result.success(timeFields);
        } catch (Exception e) {
            log.warn("获取时间字段失败（降级为空列表，前端可手输字段名）: sourceId={}, schema={}, table={}, {}",
                    id, schema, table, e.getMessage());
            return Result.success(timeFields);
        } finally {
            try { if (conn != null) conn.close(); } catch (Exception ignore) { }
        }
    }

    /**
     * 判断列是否为时间/日期类：JDBC 标准类型（DATE/TIME/TIMESTAMP 及 WITH_TIMEZONE 变体）
     * + 方言扩展值（Oracle -101/-102、SQL Server -155 datetimeoffset），
     * 并以源类型名兜底（如 MySQL DATETIME、PostgreSQL timestamptz 的驱动差异）
     */
    private boolean isTimeLikeColumn(ColumnMeta col) {
        Integer t = col.getJdbcType();
        if (t != null && (t == java.sql.Types.DATE || t == java.sql.Types.TIME
                || t == java.sql.Types.TIMESTAMP || t == 2012 || t == 2013 || t == 2014
                || t == -101 || t == -102 || t == -155)) {
            return true;
        }
        String tn = col.getOriginalTypeName() != null ? col.getOriginalTypeName().toUpperCase() : "";
        return tn.contains("DATE") || tn.contains("TIME");
    }

    @ApiOperation("测试数据源连接（提交完整连接信息，用于新增/编辑对话框）")
    @PostMapping("/test")
    public Result<?> testConnection(@RequestBody DataSource dataSource) {
        try {
            String password = dataSource.getPassword();
            // 编辑模式下密码为空或脱敏值时，从 DB 读取真实密码
            if ((password == null || password.isEmpty() || "******".equals(password))
                    && dataSource.getId() != null) {
                DataSource existing = dataSourceMapper.selectById(dataSource.getId());
                if (existing != null) {
                    password = existing.getPassword();
                }
            }
            String url = buildJdbcUrl(dataSource.getDbType(), dataSource.getHost(),
                    dataSource.getPort(), dataSource.getDbName());
            Class.forName(getDriverClass(dataSource.getDbType()));
            java.sql.Connection conn = java.sql.DriverManager.getConnection(
                    url, dataSource.getUsername(), password);
            conn.close();
            return Result.success("连接成功");
        } catch (Exception e) {
            log.error("连接测试失败", e);
            return Result.fail(500, "连接失败: " + e.getMessage());
        }
    }

    /**
     * 根据已保存的数据源 ID 测试连接
     * 从数据库读取真实密码（已加密存储），避免前端传递脱敏密码导致认证失败。
     * 用于数据源管理列表中已保存数据源的"测试连接"操作。
     */
    @ApiOperation("根据数据源ID测试连接（从DB读取真实密码）")
    @PostMapping("/{id}/test")
    public Result<?> testConnectionById(@PathVariable Long id) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }
        try {
            String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
            Class.forName(getDriverClass(ds.getDbType()));
            java.sql.Connection conn = java.sql.DriverManager.getConnection(
                    url, ds.getUsername(), ds.getPassword());
            conn.close();
            return Result.success("连接成功");
        } catch (Exception e) {
            log.error("连接测试失败: sourceId={}", id, e);
            return Result.fail(500, "连接失败: " + e.getMessage());
        }
    }

    @ApiOperation("复制数据源（后端读取真实密码，自动生成不重复名称）")
    @PostMapping("/{id}/copy")
    public Result<?> copySource(@PathVariable Long id) {
        DataSource src = dataSourceMapper.selectById(id);
        if (src == null) {
            return Result.fail(404, "数据源不存在");
        }
        // 生成不重复的名称：原名称_copy，若冲突则追加数字后缀
        String baseName = src.getName() + "_copy";
        String newName = baseName;
        int suffix = 1;
        while (dataSourceMapper.selectCount(
                new LambdaQueryWrapper<DataSource>().eq(DataSource::getName, newName)) > 0) {
            newName = baseName + suffix;
            suffix++;
        }
        // 构建新数据源，重置主键和审计字段
        DataSource copy = new DataSource();
        copy.setName(newName);
        copy.setDbType(src.getDbType());
        copy.setHost(src.getHost());
        copy.setPort(src.getPort());
        copy.setDbName(src.getDbName());
        copy.setUsername(src.getUsername());
        copy.setPassword(src.getPassword()); // 使用 DB 中的真实密码
        copy.setCharset(src.getCharset());
        copy.setCreateBy(src.getCreateBy());
        dataSourceMapper.insert(copy);
        copy.setPassword("******");
        return Result.success(copy);
    }

    @ApiOperation("获取所有数据源（下拉选择用）")
    @GetMapping("/all")
    public Result<List<DataSource>> listAll() {
        List<DataSource> list = dataSourceMapper.selectList(
                new LambdaQueryWrapper<DataSource>().orderByDesc(DataSource::getCreateTime));
        list.forEach(ds -> ds.setPassword("******"));
        return Result.success(list);
    }

    @ApiOperation("获取指定数据源下的 Schema 列表")
    @GetMapping("/{sourceId}/schemas")
    public Result<List<String>> getSchemas(@PathVariable Long sourceId) {
        DataSource ds = dataSourceMapper.selectById(sourceId);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }
        try {
            String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
            Class.forName(getDriverClass(ds.getDbType()));
            java.sql.Connection conn = java.sql.DriverManager.getConnection(url, ds.getUsername(), ds.getPassword());
            List<String> schemas = new java.util.ArrayList<>();
            try (java.sql.ResultSet rs = conn.getMetaData().getSchemas()) {
                while (rs.next()) {
                    String schemaName = rs.getString("TABLE_SCHEM");
                    if (schemaName != null && !schemaName.trim().isEmpty()) {
                        schemas.add(schemaName);
                    }
                }
            }
            conn.close();
            return Result.success(schemas);
        } catch (Exception e) {
            log.error("获取Schema列表失败", e);
            return Result.fail(500, "获取Schema列表失败: " + e.getMessage());
        }
    }

    @ApiOperation("获取指定数据源下的所有表清单（支持按多个Schema过滤，逗号分隔）")
    @GetMapping("/{sourceId}/tables")
    public Result<List<Map<String, Object>>> getTables(@PathVariable Long sourceId,
                                                        @RequestParam(required = false) String schema) {
        DataSource ds = dataSourceMapper.selectById(sourceId);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }
        try {
            String url = buildJdbcUrl(ds.getDbType(), ds.getHost(), ds.getPort(), ds.getDbName());
            Class.forName(getDriverClass(ds.getDbType()));
            java.sql.Connection conn = java.sql.DriverManager.getConnection(url, ds.getUsername(), ds.getPassword());
            java.sql.DatabaseMetaData metaData = conn.getMetaData();
            List<Map<String, Object>> tables = new java.util.ArrayList<>();

            // 支持逗号分隔的多个 Schema
            java.util.Set<String> schemaSet = new java.util.LinkedHashSet<>();
            if (schema != null && !schema.trim().isEmpty()) {
                for (String s : schema.split(",")) {
                    String trimmed = s.trim();
                    if (!trimmed.isEmpty()) {
                        schemaSet.add(trimmed);
                    }
                }
            }

            // ===== v3.8：Oracle 专用采集路径 =====
            // DatabaseMetaData.getTables 会把数据泵外部表(ET$...)/内部全局临时表(SYS_TEMP_FBT)/
            // 次级对象(MDRT_*)等非用户对象也标为 TABLE 返回，无法按字典属性过滤；
            // 改为复用 OracleMetadataExtractor（内含 v3.8 属性过滤策略：SECONDARY/NESTED/DROPPED/
            // TEMPORARY/ALL_EXTERNAL_TABLES），保证表清单与迁移引擎采集口径一致
            if ("ORACLE".equalsIgnoreCase(ds.getDbType())) {
                MetadataExtractor extractor = metadataExtractorFactory.getExtractor("ORACLE");
                java.util.List<String> targetSchemas = new java.util.ArrayList<>();
                if (schemaSet.isEmpty()) {
                    // 未指定 schema：枚举所有非系统 schema（Oracle 系统名单见 ORACLE_SYSTEM_SCHEMAS）
                    try (java.sql.ResultSet rs = metaData.getSchemas()) {
                        while (rs.next()) {
                            String sn = rs.getString("TABLE_SCHEM");
                            if (sn != null && !sn.trim().isEmpty()
                                    && !isSystemSchema(sn)
                                    && !ORACLE_SYSTEM_SCHEMAS.contains(sn.toUpperCase())) {
                                targetSchemas.add(sn);
                            }
                        }
                    }
                } else {
                    targetSchemas.addAll(schemaSet);
                }
                for (String s : targetSchemas) {
                    for (TableMeta tm : extractor.extractTables(conn, s)) {
                        Map<String, Object> table = new HashMap<>();
                        table.put("tableName", tm.getTableName());
                        table.put("schema", tm.getSchemaName());
                        table.put("remarks", tm.getComment());
                        tables.add(table);
                    }
                }
                conn.close();
                return Result.success(tables);
            }

            if (schemaSet.isEmpty()) {
                // 未指定 schema，查所有非系统 schema 下的表
                try (java.sql.ResultSet rs = metaData.getTables(null, null, "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        String tableSchema = rs.getString("TABLE_SCHEM");
                        if (tableSchema != null && isSystemSchema(tableSchema)) {
                            continue;
                        }
                        Map<String, Object> table = new java.util.HashMap<>();
                        table.put("tableName", rs.getString("TABLE_NAME"));
                        table.put("schema", tableSchema);
                        table.put("remarks", rs.getString("REMARKS"));
                        tables.add(table);
                    }
                }
            } else {
                // 逐个 schema 查询并合并
                for (String schemaName : schemaSet) {
                    try (java.sql.ResultSet rs = metaData.getTables(null, schemaName, "%", new String[]{"TABLE"})) {
                        while (rs.next()) {
                            Map<String, Object> table = new java.util.HashMap<>();
                            table.put("tableName", rs.getString("TABLE_NAME"));
                            table.put("schema", rs.getString("TABLE_SCHEM"));
                            table.put("remarks", rs.getString("REMARKS"));
                            tables.add(table);
                        }
                    }
                }
            }

            conn.close();
            return Result.success(tables);
        } catch (Exception e) {
            log.error("获取表清单失败", e);
            return Result.fail(500, "获取表清单失败: " + e.getMessage());
        }
    }

    /** 判断是否为系统 Schema（过滤 pg_catalog / information_schema 等） */
    private boolean isSystemSchema(String schema) {
        if (schema == null) return false;
        String lower = schema.toLowerCase();
        return lower.equals("pg_catalog")
                || lower.equals("information_schema")
                || lower.startsWith("pg_toast")
                || lower.startsWith("pg_temp")
                || lower.equals("sys")
                || lower.equals("sys_catalog")
                || lower.equals("performance_schema");
    }

    private String buildJdbcUrl(String dbType, String host, int port, String dbName) {
        switch (dbType.toUpperCase()) {
            case "MYSQL": return String.format("jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai", host, port, dbName);
            case "ORACLE": return String.format("jdbc:oracle:thin:@%s:%d:%s", host, port, dbName);
            case "POSTGRESQL": return String.format("jdbc:postgresql://%s:%d/%s", host, port, dbName);
            case "HIGHGO": return String.format("jdbc:highgo://%s:%d/%s", host, port, dbName);
            case "SQLSERVER": return String.format("jdbc:sqlserver://%s:%d;databaseName=%s", host, port, dbName);
            case "DAMENG": return String.format("jdbc:dm://%s:%d/%s", host, port, dbName);
            default: throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
    }

    private String getDriverClass(String dbType) {
        switch (dbType.toUpperCase()) {
            case "MYSQL": return "com.mysql.cj.jdbc.Driver";
            case "ORACLE": return "oracle.jdbc.OracleDriver";
            case "POSTGRESQL": return "org.postgresql.Driver";
            case "HIGHGO": return "com.highgo.jdbc.Driver";
            case "SQLSERVER": return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "DAMENG": return "dm.jdbc.driver.DmDriver";
            default: throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
    }
}
