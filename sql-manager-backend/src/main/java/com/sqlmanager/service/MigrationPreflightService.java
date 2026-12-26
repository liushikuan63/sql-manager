package com.sqlmanager.service;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.engine.migration.BatchReader;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.mapper.DataSourceMapper;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/** Live planning uses only metadata and SELECT. Unavailable checks retain UNKNOWN or FAILED. */
@Service
public class MigrationPreflightService {
    private final DataSourceMapper sources;
    private final JdbcConnectionFactory connections;
    private final MetadataExtractorFactory metadata;
    private final TargetTablePlanner planner;
    private final DDLGeneratorFactory ddl;
    private final ProjectDependencyPlanner dependencies;
    private final MigrationDestinationPlanner destinations;
    private final ObjectMapper json;
    @Value("${migration.migrate-secondary-indexes:true}")
    private boolean migrateSecondaryIndexes = true;
    @Value("${migration.index-create-timing:AFTER_DATA}")
    private String indexCreateTiming = "AFTER_DATA";

    public MigrationPreflightService(DataSourceMapper sources, JdbcConnectionFactory connections,
            MetadataExtractorFactory metadata, TargetTablePlanner planner, DDLGeneratorFactory ddl,
            ProjectDependencyPlanner dependencies, MigrationDestinationPlanner destinations, ObjectMapper json) {
        this.sources = sources; this.connections = connections; this.metadata = metadata; this.planner = planner;
        this.ddl = ddl; this.dependencies = dependencies; this.destinations = destinations;
        this.json = json.copy().configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public Report inspect(MigrationConfiguration input) {
        MigrationConfiguration configuration = normalize(input);
        MigrationConfiguration.Project project = configuration.getProject();
        DataSource source = sources.selectById(project.getSrcSourceId());
        DataSource target = sources.selectById(project.getDestSourceId());
        if (source == null || target == null) throw problem(404, "m3.sourceMissing", "源数据源或目标数据源不存在");
        if (!metadata.isSupported(source.getDbType()) || !metadata.isSupported(target.getDbType()) || !ddl.isSupported(target.getDbType()))
            throw problem(422, "m3.unsupportedDatabase", "当前数据库缺少可靠的元数据或 DDL 规划能力");
        Report report = new Report();
        report.setConfiguration(configuration); report.setCheckedAt(Instant.now().toString());
        report.setSourceConfigHash(hash(connectionConfiguration(source))); report.setTargetConfigHash(hash(connectionConfiguration(target)));
        List<Object> stableMetadata = new ArrayList<>();
        try (Connection src = connections.getConnection(source); Connection dest = connections.getConnection(target)) {
            if (src == null || dest == null) throw new SQLException("connection unavailable");
            readOnly(src, report, "sourceReadOnly"); readOnly(dest, report, "targetReadOnly");
            report.check("connections", "PASSED", "源和目标连接已实际建立");
            MetadataExtractor sourceMetadata = metadata.getExtractor(source.getDbType());
            MetadataExtractor targetMetadata = metadata.getExtractor(target.getDbType());
            Set<String> occupied = destinations.occupied(target);
            List<MigrationTask> plannedTasks = new ArrayList<>();
            Set<Long> selectedIds = new LinkedHashSet<>();
            long sequence = 0;
            for (MigrationConfiguration.Task task : configuration.getTasks()) {
                if (task.getSrcSchema() == null) task.setSrcSchema(MigrationDestinationPlanner.namespace(src, source.getDbType()));
                if (task.getDestSchema() == null) task.setDestSchema(MigrationDestinationPlanner.namespace(dest, target.getDbType()));
                TableCheck table = new TableCheck();
                table.setSource(task.getSrcSchema() + "." + task.getSrcTable());
                table.setTarget(task.getDestSchema() + "." + task.getDestTable());
                report.getTables().add(table);
                if (!namespaceExists(dest, target.getDbType(), task.getDestSchema())) {
                    table.check("targetNamespace", "FAILED", "目标 Schema 或数据库不存在，或当前连接无法读取其元数据"); continue;
                }
                table.check("targetNamespace", "PASSED", "已通过 JDBC 元数据确认目标 Schema 或数据库存在");
                if (DestinationIdentityGuard.isSameTarget(source, target)
                        && MigrationDestinationPlanner.key(task.getSrcSchema(), task.getSrcTable())
                        .equals(MigrationDestinationPlanner.key(task.getDestSchema(), task.getDestTable()))) {
                    table.check("targetConflict", "FAILED", "源表与目标表指向同一对象"); continue;
                }
                if (!occupied.add(MigrationDestinationPlanner.key(task.getDestSchema(), task.getDestTable()))) {
                    table.check("targetConflict", "FAILED", "目标表已被其它任务使用，或多个源表映射到同一目标"); continue;
                }
                table.check("targetConflict", "PASSED", "目标 namespace 与表名没有迁移任务占用冲突");
                try {
                    TableMeta sourceTable = sourceMetadata.extractFullTable(src, task.getSrcSchema(), task.getSrcTable());
                    MigrationTask entity = task.entity(null);
                    String predicate = MigrationScopeValidator.validate(entity, sourceTable, source.getDbType());
                    table.setSourcePredicate(predicate);
                    table.check("sourceMetadata", "PASSED", "已读取源表字段、主键和索引");
                    probeSource(src, task, predicate, source.getDbType());
                    table.check("sourceScope", "PASSED", "过滤表达式和时间字段已通过只读 SQL 检查");
                    boolean hasPk = !sourceTable.getPrimaryKeyColumnNames().isEmpty();
                    boolean physicalCursor = "ORACLE".equalsIgnoreCase(source.getDbType()) || "DAMENG".equalsIgnoreCase(source.getDbType());
                    table.check("stableCursor", task.getMigrateMode() == 1 || hasPk || physicalCursor ? "PASSED" : "FAILED",
                            task.getMigrateMode() == 1 ? "仅结构迁移无需数据游标" : hasPk ? "使用元数据确认的完整主键游标"
                                    : physicalCursor ? "使用现有 Oracle/达梦 ROWID 游标" : "源表缺少受支持的稳定游标");
                    boolean exists = tableExists(dest, target.getDbType(), task.getDestSchema(), task.getDestTable());
                    boolean generateStructure = MigrationDestinationPlanner.shouldGenerateStructure(task.getMigrateMode(),
                            project.getCreateTableStrategy(), project.getConflictStrategy(), exists);
                    TargetTablePlanner.Plan plan = planner.plan(source.getDbType(), target.getDbType(), sourceTable,
                            task.getDestSchema(), task.getDestTable(), generateStructure,
                            migrateSecondaryIndexes && !"NONE".equalsIgnoreCase(indexCreateTiming));
                    table.setDdl(generateStructure ? ddl.getGenerator(target.getDbType()).generateCreateTable(plan.getTargetTable()) : null);
                    table.setColumnMappings(plan.getColumnMappings());
                    table.check("mappingCapacity", "PASSED", "目标类型、身份列及适用的索引键/行容量规划通过");
                    table.setTargetExists(exists);
                    TableMeta actualTarget = exists ? targetMetadata.extractFullTable(dest, task.getDestSchema(), task.getDestTable()) : null;
                    inspectTargetPolicy(table, project, task, exists, actualTarget, plan.getTargetTable());
                    stableMetadata.add(Arrays.asList(table.getSource(), stableTable(sourceTable), table.getTarget(), exists,
                            actualTarget == null ? null : stableTable(actualTarget), stableTable(plan.getTargetTable()), plan.getColumnMappings()));
                    entity.setId(++sequence); plannedTasks.add(entity); selectedIds.add(sequence);
                } catch (TargetTablePlanner.PlanningException failure) {
                    table.getChecks().add(new Check("mappingCapacity", "FAILED", failure.getMessage(),
                            failure.getMessageKey(), failure.getMessageArgs()));
                } catch (IllegalArgumentException | com.sqlmanager.engine.validation.ValidationScopeException failure) {
                    table.check("sourceScope", "FAILED", "源表或过滤/时间范围无效，请核对当前元数据和配置");
                } catch (Exception failure) {
                    table.check("liveMetadata", "FAILED", "实时元数据或只读查询失败，尚未确认该表可迁移");
                }
            }
            project.setSrcSchema(configuration.getTasks().stream().map(MigrationConfiguration.Task::getSrcSchema).distinct().collect(Collectors.joining(",")));
            project.setDestSchema(configuration.getTasks().stream().map(MigrationConfiguration.Task::getDestSchema).distinct().collect(Collectors.joining(",")));
            if (plannedTasks.size() == configuration.getTasks().size()) {
                inspectDependencies(src, source.getDbType(), plannedTasks, selectedIds, report, stableMetadata);
            } else report.check("dependencies", "UNKNOWN", "表检查未完成，未分析完整依赖");
            report.check("writePermissions", "UNKNOWN", "预检仅执行读取，DDL 和写入权限将在执行时由数据库检查");
            report.check("diskCapacity", "UNKNOWN", "未检测目标磁盘容量、实时锁竞争及数据库配额");
            report.setValid(report.getChecks().stream().noneMatch(c -> "FAILED".equals(c.getStatus()))
                    && report.getTables().stream().flatMap(t -> t.getChecks().stream()).noneMatch(c -> "FAILED".equals(c.getStatus())));
            report.setMetadataHash(hash(stableMetadata));
            report.setPlanHash(hash(Arrays.asList(configuration, report.getSourceConfigHash(), report.getTargetConfigHash(),
                    report.getMetadataHash(), migrateSecondaryIndexes, indexCreateTiming)));
            return report;
        } catch (Problem failure) { throw failure;
        } catch (Exception failure) { throw problem(503, "m3.connectionFailed", "实时预检连接或元数据读取失败，请检查后重试"); }
    }

    public MigrationConfiguration normalize(MigrationConfiguration input) {
        if (input == null || input.getVersion() != 1 || input.getProject() == null || input.getTasks() == null
                || input.getTasks().isEmpty() || input.getTasks().size() > 1000)
            throw problem(400, "m3.invalidConfiguration", "迁移配置版本或任务数量无效，支持版本 1 和 1–1000 张表");
        MigrationConfiguration copy = json.convertValue(input, MigrationConfiguration.class);
        MigrationConfiguration.Project project = copy.getProject();
        project.setName(text(project.getName(), 128, true)); project.setDescription(multiline(project.getDescription(), 2000));
        if (project.getSrcSourceId() == null || project.getDestSourceId() == null || project.getSrcSourceId() <= 0
                || project.getDestSourceId() <= 0 || project.getSrcSourceId().equals(project.getDestSourceId()))
            throw problem(400, "m3.invalidConfiguration", "请选择不同的有效源数据源和目标数据源");
        project.setCreateTableStrategy(project.getCreateTableStrategy() == null ? 1 : project.getCreateTableStrategy());
        project.setConflictStrategy(project.getConflictStrategy() == null ? 1 : project.getConflictStrategy());
        if (project.getCreateTableStrategy() < 1 || project.getCreateTableStrategy() > 4 || project.getConflictStrategy() < 1 || project.getConflictStrategy() > 3)
            throw problem(400, "m3.invalidConfiguration", "建表策略或冲突策略无效");
        project.setSrcSchema(text(project.getSrcSchema(), 2000, false)); project.setDestSchema(text(project.getDestSchema(), 2000, false));
        Set<String> selected = new HashSet<>();
        for (MigrationConfiguration.Task task : copy.getTasks()) {
            if (task == null) throw problem(400, "m3.invalidConfiguration", "任务配置不能为空");
            task.setSrcSchema(text(task.getSrcSchema(), 128, false)); task.setDestSchema(text(task.getDestSchema(), 128, false));
            task.setSrcTable(text(task.getSrcTable(), 128, true)); task.setDestTable(text(task.getDestTable(), 128, true));
            if (!selected.add(Objects.toString(task.getSrcSchema(), "") + '\0' + task.getSrcTable()))
                throw problem(400, "m3.invalidConfiguration", "同一源表不能重复选择");
            task.setMigrateMode(task.getMigrateMode() == null ? 3 : task.getMigrateMode());
            task.setBatchSize(task.getBatchSize() == null ? 10000 : task.getBatchSize());
            if (task.getMigrateMode() < 1 || task.getMigrateMode() > 3 || task.getBatchSize() < 1 || task.getBatchSize() > 1000000)
                throw problem(400, "m3.invalidConfiguration", "迁移模式或批次大小无效");
            if (task.getBatchIntervalMs() < 0)
                throw problem(400, "m3.invalidConfiguration", "批次间隔必须为非负整数（毫秒）");
            task.setWhereCondition(multiline(task.getWhereCondition(), 1024));
            task.setTimeField(text(task.getTimeField(), 128, false)); task.setTimeStart(text(task.getTimeStart(), 19, false));
            task.setTimeEnd(text(task.getTimeEnd(), 19, false));
        }
        return copy;
    }

    private String text(String value, int limit, boolean required) {
        String result = MigrationScopeValidator.trim(value);
        if ((required && result == null) || (result != null && (result.length() > limit || result.chars().anyMatch(c -> c < 32))))
            throw problem(400, "m3.invalidConfiguration", "配置字段缺失、过长或包含控制字符");
        return result;
    }

    private String multiline(String value, int limit) {
        String result = MigrationScopeValidator.trim(value);
        if (result != null && (result.length() > limit || result.chars().anyMatch(c -> c < 32 && c != 9 && c != 10 && c != 13)))
            throw problem(400, "m3.invalidConfiguration", "配置字段过长或包含无效控制字符");
        return result;
    }

    public String hash(Object value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value));
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) hex.append(String.format("%02x", b & 255));
            return hex.toString();
        } catch (Exception failure) { throw new IllegalStateException("无法生成迁移配置摘要", failure); }
    }

    private Object stableTable(TableMeta table) {
        ObjectNode node = json.valueToTree(table);
        node.remove("estimatedRowCount");
        return node;
    }

    private Object connectionConfiguration(DataSource source) {
        ObjectNode node = json.valueToTree(source);
        node.remove(Arrays.asList("name", "createBy", "createTime", "updateTime", "deleted"));
        return node;
    }

    private void readOnly(Connection connection, Report report, String code) {
        try { connection.setReadOnly(true); report.check(code, "PASSED", "已设置只读 JDBC 连接"); }
        catch (SQLException failure) { report.check(code, "UNKNOWN", "驱动不支持只读连接标记，预检仍仅执行读取"); }
    }

    private void probeSource(Connection connection, MigrationConfiguration.Task task, String predicate, String type) throws SQLException {
        String sql = "SELECT * FROM " + BatchReader.quoteSourceTable(task.getSrcSchema(), task.getSrcTable(), type)
                + " WHERE " + (predicate.isEmpty() ? "1=0" : "(" + predicate + ") AND 1=0");
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (ResultSet ignored = statement.executeQuery(sql)) { }
        }
    }

    private boolean tableExists(Connection connection, String type, String schema, String table) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        String escape = meta.getSearchStringEscape();
        String pattern = escape == null || escape.isEmpty() ? table : table.replace(escape, escape + escape)
                .replace("_", escape + "_").replace("%", escape + "%");
        try (ResultSet rows = meta.getTables("MYSQL".equalsIgnoreCase(type) ? schema : connection.getCatalog(),
                "MYSQL".equalsIgnoreCase(type) ? null : schema, pattern, new String[]{"TABLE"})) {
            if (rows == null) throw new SQLException("missing table metadata");
            while (rows.next()) if (table.equals(rows.getString("TABLE_NAME"))) return true;
            return false;
        }
    }

    private boolean namespaceExists(Connection connection, String type, String namespace) throws SQLException {
        boolean mysql = "MYSQL".equalsIgnoreCase(type);
        try (ResultSet rows = mysql ? connection.getMetaData().getCatalogs() : connection.getMetaData().getSchemas()) {
            if (rows == null) throw new SQLException("missing namespace metadata");
            while (rows.next()) if (namespace.equals(rows.getString(mysql ? "TABLE_CAT" : "TABLE_SCHEM"))) return true;
            return false;
        }
    }

    private void inspectTargetPolicy(TableCheck result, MigrationConfiguration.Project project, MigrationConfiguration.Task task,
            boolean exists, TableMeta actual, TableMeta planned) {
        boolean structure = task.getMigrateMode() != 2;
        boolean overwrite = structure && (project.getCreateTableStrategy() == 2
                || project.getCreateTableStrategy() == 1 && project.getConflictStrategy() == 2);
        if (structure && exists && project.getCreateTableStrategy() == 1 && project.getConflictStrategy() == 3) {
            result.check("targetPolicy", "FAILED", "目标表已存在，当前冲突策略要求报错"); return;
        }
        if (!exists && (!structure || project.getCreateTableStrategy() == 3)) {
            result.check("targetPolicy", "FAILED", "目标表不存在，当前策略不会创建目标表"); return;
        }
        result.check("targetPolicy", overwrite && exists ? "WARNING" : "PASSED", overwrite && exists
                ? "执行将删除并重建已存在目标表，现有目标数据会被覆盖" : exists ? "执行将保留已存在目标表" : "执行将创建目标表");
        if (exists && !overwrite && task.getMigrateMode() != 1) {
            if (actual == null || actual.getColumns() == null || actual.getColumns().isEmpty()) {
                result.check("targetColumns", "FAILED", "无法确认已存在目标表的字段"); return;
            }
            Map<String, ColumnMeta> columns = actual.getColumns().stream().collect(Collectors.toMap(ColumnMeta::getColumnName, c -> c));
            boolean compatible = planned.getColumns().stream().allMatch(column -> {
                ColumnMeta target = columns.get(column.getColumnName());
                return target != null && Objects.equals(column.getJdbcType(), target.getJdbcType())
                        && (!positive(column.getCharMaxLength()) || !positive(target.getCharMaxLength()) || target.getCharMaxLength() >= column.getCharMaxLength())
                        && numericCapacity(column, target)
                        && (column.isNullable() == target.isNullable() || target.isNullable());
            });
            Set<String> mapped = planned.getColumns().stream().map(ColumnMeta::getColumnName).collect(Collectors.toSet());
            boolean requiredExtra = actual.getColumns().stream().anyMatch(c -> !mapped.contains(c.getColumnName()) && !c.isNullable()
                    && !c.isAutoIncrement() && MigrationScopeValidator.trim(c.getDefaultValue()) == null);
            result.check("targetColumns", compatible && !requiredExtra ? "PASSED" : "FAILED", compatible && !requiredExtra
                    ? "已存在目标表字段类型和声明容量通过保守兼容检查" : "已存在目标字段类型/容量或额外非空列不兼容，请调整目标或建表策略");
            result.check("targetConstraints", "UNKNOWN", "现有目标的触发器、检查约束和实时数据冲突由数据库在执行时检查");
        }
    }

    private boolean positive(Integer value) { return value != null && value > 0; }

    private boolean numericCapacity(ColumnMeta source, ColumnMeta target) {
        if (!positive(source.getPrecision()) || !positive(target.getPrecision())) return true;
        if (source.getScale() == null || target.getScale() == null) return target.getPrecision() >= source.getPrecision();
        return target.getScale() >= source.getScale()
                && target.getPrecision() - target.getScale() >= source.getPrecision() - source.getScale();
    }

    private void inspectDependencies(Connection source, String type, List<MigrationTask> tasks, Set<Long> selected,
                                     Report report, List<Object> fingerprints) {
        try {
            ProjectDependencyPlanner.DependencyPlan plan = dependencies.inspectConstraints(source, type, tasks, selected);
            boolean valid = plan.getCyclicComponents().isEmpty() && plan.getExternalParentTables().isEmpty()
                    && plan.getBlockedUnselectedParentTaskIds().isEmpty() && plan.getPartialParentTaskIds().isEmpty();
            report.setExecutionOrder(plan.getOrderedTasks().stream().map(t -> t.getSrcSchema() + "." + t.getSrcTable()).collect(Collectors.toList()));
            report.setExternalParents(new ArrayList<>(plan.getExternalParentTables()));
            report.check("dependencies", valid ? "PASSED" : "FAILED", valid ? "源物理外键依赖已实际分析，执行顺序已生成"
                    : "存在外部父表、非全量父表或无法延迟的循环依赖");
            report.check("deferredConstraints", plan.getDeferredCyclicComponents().isEmpty() ? "PASSED" : "WARNING",
                    plan.getDeferredCyclicComponents().isEmpty() ? "没有需要延迟安装的循环约束" : "循环依赖需要执行器完成数据迁移后安装外键");
            fingerprints.add(Arrays.asList(report.getExecutionOrder(), plan.getForeignKeyRelations(), plan.getExternalParentTables(),
                    plan.getPartialParentTaskIds(), plan.getCyclicComponents().size(), plan.getDeferredCyclicComponents().size()));
        } catch (Exception failure) { report.check("dependencies", "FAILED", "无法读取完整物理依赖，未确认安全执行顺序"); }
    }

    public static Problem problem(int status, String key, String message) { return new Problem(status, key, message); }

    public static class Problem extends RuntimeException {
        private final int status;
        private final String key;
        Problem(int status, String key, String message) { super(message); this.status = status; this.key = key; }
        public int getStatus() { return status; }
        public String getKey() { return key; }
    }

    @Data
    public static class Check {
        private final String code;
        private final String status;
        private String detail;
        private final String messageKey;
        private final Object[] messageArgs;

        public Check(String code, String status, String detail) {
            this(code, status, detail, "m3.preflight." + code + "." + status);
        }

        public Check(String code, String status, String detail, String messageKey, Object... messageArgs) {
            this.code = code;
            this.status = status;
            this.detail = detail;
            this.messageKey = messageKey;
            this.messageArgs = messageArgs.clone();
        }
    }

    @Data
    public static class TableCheck {
        private String source;
        private String target;
        private String sourcePredicate;
        private boolean targetExists;
        private String ddl;
        private Object columnMappings;
        private List<Check> checks = new ArrayList<>();
        void check(String code, String status, String detail) { checks.add(new Check(code, status, detail)); }
    }

    @Data
    public static class Report {
        private int version = 1;
        private boolean valid;
        private String checkedAt;
        private String planHash;
        private String sourceConfigHash;
        private String targetConfigHash;
        private String metadataHash;
        private MigrationConfiguration configuration;
        private List<Check> checks = new ArrayList<>();
        private List<TableCheck> tables = new ArrayList<>();
        private List<String> executionOrder = new ArrayList<>();
        private List<String> externalParents = new ArrayList<>();
        void check(String code, String status, String detail) { checks.add(new Check(code, status, detail)); }
    }
}
