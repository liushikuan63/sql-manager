package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.exception.BusinessException;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.common.security.DataSourceInputValidator;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.mapper.MigrationProjectMapper;
import com.sqlmanager.service.DestinationIdentityGuard;
import com.sqlmanager.service.validation.ValidationRepairException;
import com.sqlmanager.service.validation.ValidationRepairGuard;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;

/**
 * 数据源管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/sources")
@Api(tags = "数据源管理")
@RequireRoles({"ADMIN", "DBA"})
public class DataSourceController {

    @Autowired
    private DataSourceMapper dataSourceMapper;

    @Autowired
    private MetadataExtractorFactory metadataExtractorFactory;

    /** DBX-05 §4.4：非关系型产品走独立连接器契约，不使用 java.sql.Connection。 */
    @Autowired
    private com.sqlmanager.engine.nonrelational.NonRelationalConnectorFactory nonRelationalConnectorFactory;

    @Autowired
    private JdbcConnectionFactory jdbcConnectionFactory;

    @Autowired
    private com.sqlmanager.common.security.DataSourceCredentialResolver credentialResolver;

    @Autowired(required = false)
    private DataSourcePasswordCipher passwordCipher;

    @Autowired
    private MigrationProjectMapper projectMapper;

    @Autowired
    private ValidationRepairGuard repairGuard;

    /** Oracle 系统 schema 名单（v3.8：未指定 schema 时全库枚举需过滤，避免把 SYS/SYSTEM 等系统表纳入候选） */
    private static final Set<String> ORACLE_SYSTEM_SCHEMAS = new HashSet<>(Arrays.asList(
            "SYS", "SYSTEM", "SYSMAN", "DBSNMP", "OUTLN", "MDSYS", "ORDSYS", "CTXSYS", "XDB", "WMSYS",
            "APPQOSSYS", "OJVMSYS", "DVSYS", "AUDSYS", "GSMADMIN_INTERNAL", "DIP", "LBACSYS", "OLAPSYS",
            "SI_INFORMTN_SCHEMA", "MGMT_VIEW", "ORACLE_OCM", "SYSBACKUP", "SYSDG", "SYSKM", "ANONYMOUS", "XS$NULL"));

    private static final int MAX_METADATA_IDENTIFIER_LENGTH = 256;
    private static final int MAX_METADATA_COLUMNS = 512;

    /** 非关系型连接器需要明文凭据；版本化数据源已在调用前拒绝。 */
    private String resolveNonRelationalSecret(DataSource ds) {
        String stored = ds.getPassword();
        if (stored == null || stored.isEmpty()) {
            return "";
        }
        if (passwordCipher != null) {
            try {
                return passwordCipher.decrypt(stored);
            } catch (Exception ignored) {
                // 未加密的存量数据直接使用原值
            }
        }
        return stored;
    }

    private boolean isNonRelational(DataSource ds) {
        return nonRelationalConnectorFactory != null
                && ds != null && nonRelationalConnectorFactory.isSupported(ds.getDbType());
    }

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
        // 同批创建的数据源可能时间相同，跨页查询必须有唯一的次排序键。
        wrapper.orderByDesc(DataSource::getCreateTime).orderByDesc(DataSource::getId);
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
        DataSourceInputValidator.validate(dataSource, true);
        dataSource.setCreateBy(userId);
        dataSource.setPassword(passwordCipher.encrypt(dataSource.getPassword()));
        dataSourceMapper.insert(dataSource);
        return Result.success("创建成功");
    }

    @ApiOperation("更新数据源")
    @PutMapping("/{id}")
    @Transactional
    public Result<?> update(@PathVariable Long id, @RequestBody DataSource dataSource) {
        // Project creation and deletion use the same row lock. Once a project has
        // captured this ID, keeping connection identity immutable prevents a task
        // planned against one database from later running against another one.
        DataSource existing = dataSourceMapper.selectActiveByIdForUpdate(id);
        if (existing == null) {
            return Result.localizedFail(404, "数据源不存在", "error.source.notFound");
        }
        try (DestinationIdentityGuard.Lease lease = repairLease(existing)) {
            lease.releaseAfterTransaction();
            repairGuard.assertDataSourceSafe(id);
            return updateLocked(id, existing, dataSource);
        }
    }

    Result<?> updateLockedForTest(Long id, DataSource existing, DataSource dataSource) {
        return updateLocked(id, existing, dataSource);
    }

    private Result<?> updateLocked(Long id, DataSource existing, DataSource dataSource) {
        if (credentialResolver != null && credentialResolver.isVersioned(id)) {
            String requested = dataSource.getPassword();
            boolean attemptsCredentialWrite = requested != null && !requested.isEmpty() && !"******".equals(requested);
            if (attemptsCredentialWrite || passwordCipher != null && !passwordCipher.isEncrypted(existing.getPassword())) {
                return Result.localizedFail(409, "该数据源凭据已进入版本管理，请使用凭据迁移入口", "datasource.credentialVersionRequired");
            }
        }
        // 在密码仍为明文或脱敏占位时校验输入；加密后的密文长度不能按明文规则校验。
        DataSourceInputValidator.validate(dataSource, false);
        if (dataSource.getCharset() == null || dataSource.getCharset().trim().isEmpty()) {
            dataSource.setCharset(existing.getCharset());
        } else {
            dataSource.setCharset(dataSource.getCharset().trim());
        }

        String requestedPassword = dataSource.getPassword();
        boolean replacesPassword = requestedPassword != null
                && !requestedPassword.isEmpty()
                && !"******".equals(requestedPassword);
        long references = projectMapper.selectCount(new LambdaQueryWrapper<com.sqlmanager.entity.MigrationProject>()
                .eq(com.sqlmanager.entity.MigrationProject::getSrcSourceId, id)
                .or()
                .eq(com.sqlmanager.entity.MigrationProject::getDestSourceId, id));
        if (references > 0 && (replacesPassword || connectionIdentityChanged(existing, dataSource))) {
            return Result.localizedFail(409,
                    "该数据源已被 " + references
                            + " 个迁移项目引用；只能修改名称。请复制数据源并为新连接创建新项目",
                    "datasource.connectionImmutable", references);
        }

        // 如果密码为空或脱敏值 "******"，则保留现有凭据；历史安装中无 v1: 前缀
        // 的明文凭据在此次安全更新中立即升级为 AES-GCM 密文，不再无限期保留。
        String persistedPassword;
        if (!replacesPassword) {
            String storedPassword = existing.getPassword();
            if (!passwordCipher.isEncrypted(storedPassword)) {
                DataSourceInputValidator.validatePassword(storedPassword, true);
                persistedPassword = passwordCipher.encrypt(storedPassword);
                log.info("已在数据源更新时升级历史明文密码: sourceId={}", id);
            } else {
                persistedPassword = storedPassword;
            }
        } else {
            persistedPassword = passwordCipher.encrypt(requestedPassword);
        }

        // Build the update explicitly so request-only fields cannot change logical
        // deletion state or creation audit fields through mass assignment.
        DataSource update = new DataSource();
        update.setId(id);
        update.setName(dataSource.getName());
        update.setDbType(dataSource.getDbType());
        update.setHost(dataSource.getHost());
        update.setPort(dataSource.getPort());
        update.setDbName(dataSource.getDbName());
        update.setUsername(dataSource.getUsername());
        update.setPassword(persistedPassword);
        update.setCharset(dataSource.getCharset());
        dataSourceMapper.updateById(update);
        return Result.success("更新成功");
    }

    private boolean connectionIdentityChanged(DataSource existing, DataSource requested) {
        return !Objects.equals(existing.getDbType(), requested.getDbType())
                || !Objects.equals(existing.getHost(), requested.getHost())
                || !Objects.equals(existing.getPort(), requested.getPort())
                || !Objects.equals(existing.getDbName(), requested.getDbName())
                || !Objects.equals(existing.getUsername(), requested.getUsername())
                || !Objects.equals(existing.getCharset(), requested.getCharset());
    }

    @ApiOperation("删除数据源")
    @DeleteMapping("/{id}")
    @Transactional
    public Result<?> delete(@PathVariable Long id) {
        // Project creation obtains this same row lock before it records a reference.
        // This keeps the reference check and logical deletion atomic with respect to
        // concurrent project creation.
        DataSource existing = dataSourceMapper.selectActiveByIdForUpdate(id);
        if (existing == null) {
            return Result.fail(404, "数据源不存在");
        }
        try (DestinationIdentityGuard.Lease lease = repairLease(existing)) {
            lease.releaseAfterTransaction();
            repairGuard.assertDataSourceSafe(id);
            return deleteLocked(id);
        }
    }

    private DestinationIdentityGuard.Lease repairLease(DataSource existing) {
        // Repair holds source rows before the target lease. Never wait for that
        // lease while holding a row needed by another admission transaction.
        DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.tryAcquire(existing);
        if (lease == null) {
            throw new ValidationRepairException(409, "protected");
        }
        return lease;
    }

    private Result<?> deleteLocked(Long id) {
        long references = projectMapper.selectCount(new LambdaQueryWrapper<com.sqlmanager.entity.MigrationProject>()
                .eq(com.sqlmanager.entity.MigrationProject::getSrcSourceId, id)
                .or()
                .eq(com.sqlmanager.entity.MigrationProject::getDestSourceId, id));
        if (references > 0) {
            return Result.fail(409, "该数据源仍被 " + references + " 个迁移项目引用，不能删除");
        }
        dataSourceMapper.deleteById(id);
        return Result.success("删除成功");
    }

    @ApiOperation("获取指定表的列元数据")
    @GetMapping("/{id}/columns")
    public Result<List<Map<String, Object>>> getColumns(@PathVariable Long id,
                                                        @RequestParam(required = false) String schema,
                                                        @RequestParam(required = false) String table) {
        if (!isValidMetadataIdentifier(schema) || !isValidMetadataIdentifier(table)) {
            return Result.fail(400, "schema 和 table 必须为非空且不含控制字符的标识符，长度不能超过 256 个字符");
        }
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) {
            return Result.fail(404, "数据源不存在");
        }
        if (credentialResolver != null && credentialResolver.isVersioned(id)) {
            return Result.localizedFail(409, "已版本化数据源元数据暂不支持读取", "datasource.credentialVersionMetadataUnsupported");
        }
        if (isNonRelational(ds)) {
            // DBX-05 §4.4：非关系型走独立连接器（文档/宽列/图/时序），不套用关系型列口径。
            return Result.success(nonRelationalConnectorFactory.getConnector(ds.getDbType())
                    .listColumns(ds, resolveNonRelationalSecret(ds), schema, table));
        }
        boolean catalogBased = com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(ds.getDbType()) == com.sqlmanager.common.dialect.DatabaseDialectFamily.MYSQL;
        // Keep the existing strict endpoint contract for the two verified products: they use the
        // literal JDBC metadata path below, which refuses incomplete metadata instead of returning
        // an empty column list.
        boolean strictJdbcMetadata = "MYSQL".equalsIgnoreCase(ds.getDbType())
                || "POSTGRESQL".equalsIgnoreCase(ds.getDbType());
        if (!strictJdbcMetadata) {
            // DBX-06/07: every other accepted product must still return columns through its own
            // registered extractor. Before this branch existed, a HIVE/CLICKHOUSE/TDENGINE data
            // source could be created and connect successfully but the column list always came
            // back 422, which silently made the migration dialog unusable for 21 of 23 products.
            return readColumnsThroughExtractor(ds, schema, table);
        }
        // 现有 Extractor 会吞掉列/主键 SQLException；新端点直接严格读取 JDBC 元数据，
        // 不改变旧采集器或 time-fields 的兼容行为，也不把失败转换成空列/无主键。
        try (Connection conn = jdbcConnectionFactory.getConnection(ds)) {
            DatabaseMetaData metadata = conn.getMetaData();
            String catalog = catalogBased ? schema : conn.getCatalog();
            String literalSchema = catalogBased ? null : schema;
            if (catalog == null || catalog.isEmpty()) {
                throw new SQLException("Missing catalog identity");
            }
            String escape = metadata.getSearchStringEscape();
            String schemaPattern = catalogBased ? null : escapeMetadataPattern(schema, escape);
            String tablePattern = escapeMetadataPattern(table, escape);
            boolean exists = false;
            try (ResultSet rows = metadata.getTables(catalog, schemaPattern, tablePattern, new String[]{"TABLE"})) {
                while (rows.next()) {
                    if (matchesMetadataTable(rows, catalog, literalSchema, table)
                            && "TABLE".equals(rows.getString("TABLE_TYPE"))) {
                        exists = true;
                    }
                }
            }
            if (!exists) {
                return Result.fail(404, "所选表不存在或不是普通表");
            }

            Set<String> primaryKeys = new HashSet<>();
            // getPrimaryKeys 的 schema/table 是字面量，不使用 getColumns 的模式转义。
            try (ResultSet rows = metadata.getPrimaryKeys(catalog, literalSchema, table)) {
                while (rows.next()) {
                    if (!matchesMetadataTable(rows, catalog, literalSchema, table)) {
                        continue;
                    }
                    String name = rows.getString("COLUMN_NAME");
                    if (name == null || name.isEmpty() || !primaryKeys.add(name)
                            || primaryKeys.size() > MAX_METADATA_COLUMNS) {
                        throw new SQLException("Invalid primary key metadata");
                    }
                }
            }

            List<Map<String, Object>> result = new ArrayList<>();
            Set<String> columnNames = new HashSet<>();
            try (ResultSet rows = metadata.getColumns(catalog, schemaPattern, tablePattern, "%")) {
                while (rows.next()) {
                    // 即使驱动忽略模式转义，也不能混入相邻 catalog/schema/table 的同名列。
                    if (!matchesMetadataTable(rows, catalog, literalSchema, table)) {
                        continue;
                    }
                    String name = rows.getString("COLUMN_NAME");
                    Integer dataType = readMetadataInteger(rows, "DATA_TYPE");
                    Integer nullable = readMetadataInteger(rows, "NULLABLE");
                    String typeName = rows.getString("TYPE_NAME");
                    if (result.size() >= MAX_METADATA_COLUMNS || name == null || name.isEmpty()
                            || !columnNames.add(name) || dataType == null || dataType == Types.NULL
                            || typeName == null || typeName.trim().isEmpty()
                            || nullable == null || (nullable != DatabaseMetaData.columnNoNulls
                            && nullable != DatabaseMetaData.columnNullable)) {
                        throw new SQLException("Incomplete or oversized column metadata");
                    }
                    JDBCType.valueOf(dataType); // 未知 JDBC 类型不能被静默解释成 OTHER 或 0。
                    Integer columnSize = readMetadataInteger(rows, "COLUMN_SIZE");
                    Integer scale = readMetadataInteger(rows, "DECIMAL_DIGITS");
                    boolean decimal = dataType == Types.DECIMAL || dataType == Types.NUMERIC;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("columnName", name);
                    item.put("dataType", dataType);
                    item.put("primaryKey", primaryKeys.contains(name));
                    item.put("nullable", nullable == DatabaseMetaData.columnNullable);
                    item.put("typeName", typeName);
                    item.put("columnSize", columnSize);
                    item.put("decimalDigits", scale);
                    item.put("precision", decimal ? columnSize : null);
                    item.put("scale", decimal ? scale : null);
                    String autoIncrement = rows.getString("IS_AUTOINCREMENT");
                    if ("YES".equalsIgnoreCase(autoIncrement) || "NO".equalsIgnoreCase(autoIncrement)) {
                        item.put("autoIncrement", "YES".equalsIgnoreCase(autoIncrement));
                    }
                    result.add(item);
                }
            }
            if (result.isEmpty() || !columnNames.containsAll(primaryKeys)) {
                throw new SQLException("Missing columns or primary key columns");
            }
            return Result.success(result);
        } catch (Exception e) {
            // 驱动异常可能含 SQL、连接 URL 或凭据，不向响应或日志传递异常文本。
            log.warn("获取列元数据失败: sourceId={}", id);
            return Result.fail(500, "获取列元数据失败，请检查数据源连接和读取权限");
        }
    }

    /**
     * 非 MYSQL/POSTGRESQL 产品的列元数据读取路径。
     *
     * <p>走产品自己注册的 {@link MetadataExtractor}，输出结构与上面的严格 JDBC 路径保持一致
     * （columnName/dataType/primaryKey/nullable/typeName/columnSize/decimalDigits/precision/
     * scale/autoIncrement），前端不需要按产品分支。主键信息取自同一提取器的
     * {@code extractIndexes}，因为 Cassandra 的 system_schema 与 TDengine 的 information_schema
     * 在 JDBC {@code getPrimaryKeys} 下都返回空。</p>
     */
    private Result<List<Map<String, Object>>> readColumnsThroughExtractor(
            DataSource ds, String schema, String table) {
        // A product with no registered extractor (e.g. H2, or an unknown/missing type) is a client
        // error, not a server error: say so instead of failing while opening a connection.
        if (ds.getDbType() == null || !metadataExtractorFactory.isSupported(ds.getDbType())) {
            return Result.fail(422, "列元数据读取不支持该数据库类型: " + ds.getDbType());
        }
        try (Connection conn = jdbcConnectionFactory.getConnection(ds)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
            List<ColumnMeta> columns = extractor.extractColumns(conn, schema, table);
            if (columns == null || columns.isEmpty()) {
                // 表不存在与“表存在但无列”必须区分：前者是 404，后者是读取失败。
                boolean tableExists = false;
                for (TableMeta candidate : extractor.extractTables(conn, schema)) {
                    if (table.equals(candidate.getTableName())) {
                        tableExists = true;
                        break;
                    }
                }
                if (!tableExists) {
                    return Result.fail(404, "所选表不存在或不是普通表");
                }
                return Result.fail(500, "获取列元数据失败，请检查数据源连接和读取权限");
            }
            if (columns.size() > MAX_METADATA_COLUMNS) {
                return Result.fail(500, "获取列元数据失败，请检查数据源连接和读取权限");
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (ColumnMeta column : columns) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("columnName", column.getColumnName());
                item.put("dataType", column.getJdbcType());
                item.put("primaryKey", column.isPrimaryKey());
                item.put("nullable", column.isNullable());
                item.put("typeName", column.getOriginalTypeName());
                item.put("columnSize", column.getCharMaxLength() != null
                        ? column.getCharMaxLength() : column.getPrecision());
                item.put("decimalDigits", column.getScale());
                boolean decimal = column.getJdbcType() != null
                        && (column.getJdbcType() == Types.DECIMAL || column.getJdbcType() == Types.NUMERIC);
                item.put("precision", decimal ? column.getPrecision() : null);
                item.put("scale", decimal ? column.getScale() : null);
                item.put("autoIncrement", column.isAutoIncrement());
                result.add(item);
            }
            return Result.success(result);
        } catch (BusinessException e) {
            log.warn("获取列元数据失败: id={}, {}", ds.getId(), e.getMessage());
            return Result.fail(422, e.getMessage());
        } catch (Exception e) {
            // 驱动异常可能含 SQL、连接 URL 或凭据，不向响应或日志传递异常文本。
            log.warn("获取列元数据失败: id={}", ds.getId());
            return Result.fail(500, "获取列元数据失败，请检查数据源连接和读取权限");
        }
    }

    private boolean matchesMetadataTable(ResultSet rows, String catalog, String schema, String table)
            throws SQLException {
        String rowCatalog = rows.getString("TABLE_CAT");
        // pgjdbc 的行级 catalog 可为空；实际连接和元数据查询仍绑定数据库。
        return (Objects.equals(catalog, rowCatalog) || (schema != null && rowCatalog == null))
                && Objects.equals(schema, rows.getString("TABLE_SCHEM"))
                && Objects.equals(table, rows.getString("TABLE_NAME"));
    }

    private Integer readMetadataInteger(ResultSet rows, String field) throws SQLException {
        int value = rows.getInt(field);
        return rows.wasNull() ? null : value;
    }

    private String escapeMetadataPattern(String identifier, String escape) throws SQLException {
        if (escape == null || escape.isEmpty()) {
            if (identifier.indexOf('%') >= 0 || identifier.indexOf('_') >= 0) {
                throw new SQLException("Metadata pattern escaping unavailable");
            }
            return identifier;
        }
        StringBuilder pattern = new StringBuilder();
        for (int i = 0; i < identifier.length();) {
            if (identifier.startsWith(escape, i)) {
                pattern.append(escape).append(escape);
                i += escape.length();
            } else {
                char character = identifier.charAt(i++);
                if (character == '%' || character == '_') {
                    pattern.append(escape);
                }
                pattern.append(character);
            }
        }
        return pattern.toString();
    }

    private boolean isValidMetadataIdentifier(String identifier) {
        if (identifier == null || identifier.length() > MAX_METADATA_IDENTIFIER_LENGTH) {
            return false;
        }
        boolean hasText = false;
        for (int i = 0; i < identifier.length(); i++) {
            char character = identifier.charAt(i);
            if (Character.isISOControl(character)) {
                return false;
            }
            if (!Character.isWhitespace(character) && !Character.isSpaceChar(character)) {
                hasText = true;
            }
        }
        return hasText;
    }

    @ApiOperation("获取指定表的时间类型字段列表（v3.23：按时间迁移配置的下拉候选）")
    @GetMapping("/{id}/time-fields")
    public Result<List<String>> getTimeFields(@PathVariable Long id,
                                              @RequestParam String schema,
                                              @RequestParam String table) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) return Result.fail(404, "数据源不存在");
        if (credentialResolver != null && credentialResolver.isVersioned(id)) {
            return Result.localizedFail(409, "已版本化数据源元数据暂不支持读取", "datasource.credentialVersionMetadataUnsupported");
        }
        List<String> timeFields = new ArrayList<>();
        try (Connection conn = jdbcConnectionFactory.getConnection(ds)) {
            MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
            for (ColumnMeta col : extractor.extractColumns(conn, schema, table)) {
                if (isTimeLikeColumn(col)) timeFields.add(col.getColumnName());
            }
            return Result.success(timeFields);
        } catch (Exception failure) {
            log.warn("获取时间字段失败: sourceId={}", id);
            return Result.success(timeFields);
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
        if (isNonRelational(dataSource)) {
            try {
                return Result.success(nonRelationalConnectorFactory.getConnector(dataSource.getDbType())
                        .testConnection(dataSource, dataSource.getPassword()));
            } catch (Exception e) {
                log.warn("非关系型连接测试失败: {}", e.getMessage());
                return Result.fail(500, "连接失败，请检查网络地址和凭据");
            }
        }
        if (credentialResolver != null && dataSource.getId() != null && credentialResolver.isVersioned(dataSource.getId())) {
            return Result.localizedFail(409, "已版本化数据源不可使用临时凭据测试", "datasource.credentialVersionTestUnsupported");
        }
        try {
            String password = dataSource.getPassword();
            // 编辑模式下密码为空或脱敏值时，必须使用存储记录的完整连接信息。
            // 不能将某条已存凭据与请求体提供的 host/dbType/username 混用，否则具有
            // 管理权限的调用者可将凭据发送到任意主机。
            if ((password == null || password.isEmpty() || "******".equals(password))
                    && dataSource.getId() != null) {
                DataSource existing = dataSourceMapper.selectById(dataSource.getId());
                if (existing == null) {
                    return Result.fail(404, "数据源不存在");
                }
                try (java.sql.Connection conn = jdbcConnectionFactory.getConnection(existing)) {
                    // 创建连接即完成认证；连接工厂负责解密存储的凭据。
                }
                return Result.success("连接成功");
            }
            dataSource.setPassword(password);
            DataSourceInputValidator.validate(dataSource, true);
            try (java.sql.Connection conn = jdbcConnectionFactory.getConnectionWithPlainPassword(dataSource, password)) {
                // 创建连接即完成认证；try-with-resources 保证异常路径也会关闭。
            }
            return Result.success("连接成功");
        } catch (Exception e) {
            log.warn("连接测试失败: {}", e.getMessage());
            return Result.fail(500, "连接失败，请检查网络地址和凭据");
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
        if (credentialResolver != null && credentialResolver.isVersioned(id)) {
            return Result.localizedFail(409, "已版本化数据源测试连接请走精确版本读取入口", "datasource.credentialVersionTestUnsupported");
        }
        try {
            if (isNonRelational(ds)) {
                return Result.success(nonRelationalConnectorFactory.getConnector(ds.getDbType())
                        .testConnection(ds, resolveNonRelationalSecret(ds)));
            }
            try (java.sql.Connection conn = jdbcConnectionFactory.getConnection(ds)) { }
            return Result.success("连接成功");
        } catch (Exception failure) {
            log.warn("连接测试失败: sourceId={}, {}", id, failure.getMessage());
            return Result.fail(500, "连接失败，请检查数据源连接和凭据");
        }
    }

    @ApiOperation("复制数据源（后端读取真实密码，自动生成不重复名称）")
    @PostMapping("/{id}/copy")
    public Result<?> copySource(@PathVariable Long id, @RequestAttribute("userId") Long userId) {
        DataSource src = dataSourceMapper.selectById(id);
        if (src == null) {
            return Result.fail(404, "数据源不存在");
        }
        // S1 does not migrate datasource copy flows; refuse rather than copying the legacy column.
        if (credentialResolver != null && credentialResolver.isVersioned(id)) {
            return Result.localizedFail(409, "已版本化数据源暂不支持复制", "datasource.credentialVersionCopyUnsupported");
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
        String copyPassword = passwordCipher.decrypt(src.getPassword());
        DataSourceInputValidator.validatePassword(copyPassword, true);
        copy.setPassword(passwordCipher.encrypt(copyPassword));
        copy.setCharset(src.getCharset());
        copy.setCreateBy(userId);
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
        if (credentialResolver != null && credentialResolver.isVersioned(sourceId)) {
            return Result.localizedFail(409, "已版本化数据源读取请走精确版本凭据路径", "datasource.credentialVersionMetadataUnsupported");
        }
        try {
            if (isNonRelational(ds)) {
                return Result.success(nonRelationalConnectorFactory.getConnector(ds.getDbType())
                        .listSchemas(ds, resolveNonRelationalSecret(ds)));
            }
            try (java.sql.Connection conn = jdbcConnectionFactory.getConnection(ds)) {
                List<String> schemas = new java.util.ArrayList<>();
                java.sql.DatabaseMetaData metadata = conn.getMetaData();
                boolean catalogBased = com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(ds.getDbType()) == com.sqlmanager.common.dialect.DatabaseDialectFamily.MYSQL;
                try (java.sql.ResultSet rs = catalogBased ? metadata.getCatalogs() : metadata.getSchemas()) {
                    while (rs.next()) {
                        String schemaName = rs.getString(catalogBased ? "TABLE_CAT" : "TABLE_SCHEM");
                        if (schemaName != null && !schemaName.trim().isEmpty()) {
                            schemas.add(schemaName);
                        }
                    }
                }
                return Result.success(schemas);
            }
        } catch (Exception e) {
            log.warn("获取 Schema 列表失败: sourceId={}, {}", sourceId, e.getMessage());
            return Result.fail(500, "获取 Schema 列表失败，请检查数据源连接");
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
        if (credentialResolver != null && credentialResolver.isVersioned(sourceId)) {
            return Result.localizedFail(409, "已版本化数据源读取请走精确版本凭据路径", "datasource.credentialVersionMetadataUnsupported");
        }
        try {
            if (isNonRelational(ds)) {
                // DBX-05 §4.4：非关系型表/索引/label 清单走独立连接器。
                return Result.success(nonRelationalConnectorFactory.getConnector(ds.getDbType())
                        .listTables(ds, resolveNonRelationalSecret(ds), schema));
            }
            try (java.sql.Connection conn = jdbcConnectionFactory.getConnection(ds)) {
                java.sql.DatabaseMetaData metaData = conn.getMetaData();
                boolean catalogBased = com.sqlmanager.common.dialect.DatabaseProductRegistry.familyOf(ds.getDbType()) == com.sqlmanager.common.dialect.DatabaseDialectFamily.MYSQL;
                String namespaceColumn = catalogBased ? "TABLE_CAT" : "TABLE_SCHEM";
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
            //
            // DBX-06/07：同一分支现已适用于除 MYSQL/POSTGRESQL 外的所有产品。实测两类必须走
            // 提取器的真实缺陷：
            //   1) TDengine REST 驱动忽略 schema 参数，getTables 返回 82 张表，其中 36 张是
            //      information_schema 的 ins_*/perf_* 系统表，真正用户表只有 dbx_rel；
            //   2) Cassandra 的 DatabaseMetaData 全空，getTables 直接返回 0 行，表清单永远为空。
            // 提取器按产品自己查字典表（information_schema.ins_tables / system_schema.tables），
            // 口径与迁移引擎一致。
            boolean strictJdbcTableList = "MYSQL".equalsIgnoreCase(ds.getDbType())
                    || "POSTGRESQL".equalsIgnoreCase(ds.getDbType());
            if (!strictJdbcTableList && metadataExtractorFactory.isSupported(ds.getDbType())) {
                MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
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
                    if (targetSchemas.isEmpty() && ds.getDbName() != null
                            && !ds.getDbName().trim().isEmpty()) {
                        // 部分驱动（TDengine REST、Cassandra wrapper）的 getSchemas 返回空；
                        // 数据源自身声明的库就是唯一可用的命名空间。
                        targetSchemas.add(ds.getDbName().trim());
                    }
                } else {
                    targetSchemas.addAll(schemaSet);
                }
                for (String s : targetSchemas) {
                    for (TableMeta tm : extractor.extractTables(conn, s)) {
                        Map<String, Object> table = new HashMap<>();
                        table.put("tableName", tm.getTableName());
                        table.put("schema", tm.getSchemaName() != null ? tm.getSchemaName() : s);
                        table.put("remarks", tm.getComment());
                        tables.add(table);
                    }
                }
                return Result.success(tables);
            }

            if (schemaSet.isEmpty()) {
                // 未指定 schema，查所有非系统 schema 下的表
                try (java.sql.ResultSet rs = metaData.getTables(null, null, "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        String tableSchema = rs.getString(namespaceColumn);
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
                    try (java.sql.ResultSet rs = metaData.getTables(catalogBased ? schemaName : null,
                            catalogBased ? null : schemaName, "%", new String[]{"TABLE"})) {
                        while (rs.next()) {
                            Map<String, Object> table = new java.util.HashMap<>();
                            table.put("tableName", rs.getString("TABLE_NAME"));
                            table.put("schema", rs.getString(namespaceColumn));
                            table.put("remarks", rs.getString("REMARKS"));
                            tables.add(table);
                        }
                    }
                }
            }

                return Result.success(tables);
            }
        } catch (Exception e) {
            log.warn("获取表清单失败: sourceId={}, {}", sourceId, e.getMessage());
            return Result.fail(500, "获取表清单失败，请检查数据源连接");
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

}
