package com.sqlmanager.service;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.entity.MigrationTask;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Reads target-side foreign keys before a destructive table replacement. */
@Component
public class TargetForeignKeyInspector {

    private static final String POSTGRES_CONSTRAINT_STATE_SQL =
            "SELECT c.convalidated "
                    + "FROM pg_catalog.pg_constraint c "
                    + "JOIN pg_catalog.pg_class t ON t.oid = c.conrelid "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace "
                    + "WHERE c.contype = 'f' AND n.nspname = ? AND t.relname = ? AND c.conname = ?";

    private static final String SQL_SERVER_CONSTRAINT_STATE_SQL =
            "SELECT fk.is_disabled, fk.is_not_trusted "
                    + "FROM sys.foreign_keys fk "
                    + "JOIN sys.tables t ON t.object_id = fk.parent_object_id "
                    + "JOIN sys.schemas s ON s.schema_id = t.schema_id "
                    + "WHERE s.name = ? AND t.name = ? AND fk.name = ?";

    private static final String ORACLE_CONSTRAINT_STATE_SQL =
            "SELECT STATUS, VALIDATED FROM ALL_CONSTRAINTS "
                    + "WHERE CONSTRAINT_TYPE = 'R' AND OWNER = ? AND TABLE_NAME = ? "
                    + "AND CONSTRAINT_NAME = ?";

    public Set<String> findTableRelations(Connection connection, String dbType,
                                          String schema, String table) throws SQLException {
        if (connection == null || isBlank(table)) {
            throw new SQLException("目标连接或表名为空，无法检查外键关联");
        }
        String normalizedType = normalizeDbType(dbType);
        String effectiveSchema = effectiveSchema(connection, normalizedType, schema);
        String catalog = "MYSQL".equals(normalizedType)
                ? effectiveSchema : trimToNull(connection.getCatalog());
        String metadataSchema = "MYSQL".equals(normalizedType) ? null : effectiveSchema;
        DatabaseMetaData metadata = connection.getMetaData();
        Set<String> relations = new LinkedHashSet<>();
        for (String candidate : physicalTableCandidates(table, normalizedType)) {
            collect(metadata.getImportedKeys(catalog, metadataSchema, candidate),
                    "imported", relations);
            collect(metadata.getExportedKeys(catalog, metadataSchema, candidate),
                    "exported", relations);
        }
        return relations;
    }

    /**
     * Verifies that every source-side data relationship has an equivalent, active,
     * and trusted target constraint. An empty result means that all relationships
     * were proven safe; diagnostic entries are returned for semantic mismatches.
     * Metadata or state-query failures are surfaced as {@link SQLException} so the
     * caller can distinguish an unsafe target from an inspection outage.
     */
    public Set<String> findUnsafeEquivalentRelations(
            Connection connection,
            String dbType,
            Collection<ProjectDependencyPlanner.ForeignKeyRelation> sourceRelations,
            Collection<MigrationTask> projectTasks) throws SQLException {
        if (sourceRelations == null || sourceRelations.isEmpty()) {
            return Collections.emptySet();
        }
        if (connection == null) {
            throw new SQLException("目标连接为空，无法验证目标外键");
        }
        String normalizedType = normalizeDbType(dbType);
        requireSupportedTargetType(normalizedType);
        Map<Long, MigrationTask> tasksById = tasksById(projectTasks);
        Set<String> unsafe = new LinkedHashSet<>();

        if ("MYSQL".equals(normalizedType) && !isMySqlForeignKeyEnforcementEnabled(connection)) {
            unsafe.add("MYSQL session FOREIGN_KEY_CHECKS=0");
            return unsafe;
        }

        for (ProjectDependencyPlanner.ForeignKeyRelation sourceRelation : sourceRelations) {
            if (sourceRelation == null) {
                throw new SQLException("源外键规划结果包含空关系");
            }
            MigrationTask childTask = tasksById.get(sourceRelation.getChildTaskId());
            MigrationTask parentTask = tasksById.get(sourceRelation.getParentTaskId());
            String sourceDescription = describeSourceRelation(sourceRelation);
            if (childTask == null || parentTask == null) {
                unsafe.add(sourceDescription + " 的目标任务映射缺失");
                continue;
            }

            TargetEndpoint child = targetEndpoint(connection, normalizedType, childTask);
            TargetEndpoint parent = targetEndpoint(connection, normalizedType, parentTask);
            if (child == null || parent == null) {
                unsafe.add(sourceDescription + " 的目标 schema 或表名为空");
                continue;
            }

            List<TargetForeignKey> targetRelations = readImportedRelations(
                    connection, normalizedType, child);
            boolean equivalentAndActive = false;
            boolean equivalentButInactive = false;
            for (TargetForeignKey targetRelation : targetRelations) {
                if (!isEquivalent(sourceRelation, child, parent, targetRelation, normalizedType)) {
                    continue;
                }
                if (isConstraintActiveAndTrusted(connection, normalizedType, targetRelation)) {
                    equivalentAndActive = true;
                    break;
                }
                equivalentButInactive = true;
            }
            if (!equivalentAndActive) {
                unsafe.add(sourceDescription + (equivalentButInactive
                        ? " 的目标等价外键未启用或未经验证"
                        : " 在目标端不存在等价外键"));
            }
        }
        return unsafe;
    }

    /**
     * Reads the destination-side imported foreign keys of one table in the same
     * canonical form used by the equivalence check. Callers use this both to
     * verify semantics and to skip constraints that already exist, which keeps
     * deferred constraint installation idempotent across re-runs.
     */
    public List<TargetForeignKey> readTargetForeignKeys(Connection connection, String dbType,
                                                        String schema, String table)
            throws SQLException {
        if (connection == null) {
            throw new SQLException("目标连接为空，无法读取目标外键");
        }
        String normalizedTable = trimToNull(table);
        if (normalizedTable == null) {
            return new ArrayList<>();
        }
        String normalizedType = normalizeDbType(dbType);
        requireSupportedTargetType(normalizedType);
        String effective = effectiveSchema(connection, normalizedType, schema);
        if (effective == null) {
            return new ArrayList<>();
        }
        TargetEndpoint child = new TargetEndpoint(
                normalizeIdentifier(effective, normalizedType),
                normalizeIdentifier(normalizedTable, normalizedType));
        return readImportedRelations(connection, normalizedType, child);
    }

    /**
     * Resolves the physical namespace used by target metadata and DDL for one
     * destination schema, applying the same defaulting and PostgreSQL-family
     * case folding as {@link #readTargetForeignKeys}.
     */
    public String resolveSchema(Connection connection, String dbType, String schema)
            throws SQLException {
        if (connection == null) {
            throw new SQLException("目标连接为空，无法解析目标 schema");
        }
        return effectiveSchema(connection, normalizeDbType(dbType), schema);
    }

    private Map<Long, MigrationTask> tasksById(Collection<MigrationTask> tasks)
            throws SQLException {
        Map<Long, MigrationTask> result = new HashMap<>();
        if (tasks == null) {
            return result;
        }
        for (MigrationTask task : tasks) {
            if (task == null || task.getId() == null) {
                throw new SQLException("迁移任务缺少 ID，无法映射目标外键");
            }
            MigrationTask previous = result.put(task.getId(), task);
            if (previous != null) {
                throw new SQLException("迁移任务 ID 重复，无法映射目标外键: " + task.getId());
            }
        }
        return result;
    }

    private TargetEndpoint targetEndpoint(Connection connection, String dbType,
                                          MigrationTask task) throws SQLException {
        String table = trimToNull(task.getDestTable());
        if (table == null) {
            return null;
        }
        String schema = effectiveSchema(connection, dbType, task.getDestSchema());
        if (schema == null) {
            return null;
        }
        return new TargetEndpoint(normalizeIdentifier(schema, dbType),
                normalizeIdentifier(table, dbType));
    }

    private List<TargetForeignKey> readImportedRelations(Connection connection,
                                                         String dbType,
                                                         TargetEndpoint child)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = "MYSQL".equals(dbType)
                ? child.schema : trimToNull(connection.getCatalog());
        String schema = "MYSQL".equals(dbType) ? null : child.schema;
        ResultSet rows = metadata.getImportedKeys(catalog, schema, child.table);
        if (rows == null) {
            throw new SQLException("JDBC 驱动未返回目标端 imported 外键元数据结果集: "
                    + child.qualifiedName());
        }
        Map<String, TargetForeignKeyBuilder> builders = new LinkedHashMap<>();
        try (ResultSet resultSet = rows) {
            while (resultSet.next()) {
                String name = trimToNull(resultSet.getString("FK_NAME"));
                String parentTable = trimToNull(resultSet.getString("PKTABLE_NAME"));
                String childTable = trimToNull(resultSet.getString("FKTABLE_NAME"));
                String childColumn = trimToNull(resultSet.getString("FKCOLUMN_NAME"));
                String parentColumn = trimToNull(resultSet.getString("PKCOLUMN_NAME"));
                int keySequence = resultSet.getShort("KEY_SEQ");
                if (name == null || parentTable == null || childTable == null
                        || childColumn == null || parentColumn == null || keySequence <= 0) {
                    throw new SQLException("目标外键元数据不完整，无法验证: "
                            + child.qualifiedName());
                }
                String parentSchema = "MYSQL".equals(dbType)
                        ? firstNonBlank(resultSet.getString("PKTABLE_CAT"),
                                resultSet.getString("PKTABLE_SCHEM"), child.schema)
                        : firstNonBlank(resultSet.getString("PKTABLE_SCHEM"), child.schema);
                String relationChildSchema = "MYSQL".equals(dbType)
                        ? firstNonBlank(resultSet.getString("FKTABLE_CAT"),
                                resultSet.getString("FKTABLE_SCHEM"), child.schema)
                        : firstNonBlank(resultSet.getString("FKTABLE_SCHEM"), child.schema);
                if (parentSchema == null || relationChildSchema == null) {
                    throw new SQLException("目标外键 schema 元数据不完整，无法验证: "
                            + child.qualifiedName() + " foreignKey=" + name);
                }
                TargetEndpoint actualChild = new TargetEndpoint(
                        normalizeIdentifier(relationChildSchema, dbType),
                        normalizeIdentifier(childTable, dbType));
                TargetEndpoint actualParent = new TargetEndpoint(
                        normalizeIdentifier(parentSchema, dbType),
                        normalizeIdentifier(parentTable, dbType));
                String relationKey = normalizeIdentifier(name, dbType) + '\u0000'
                        + actualChild.qualifiedName() + '\u0000' + actualParent.qualifiedName();
                builders.computeIfAbsent(relationKey, ignored ->
                                new TargetForeignKeyBuilder(name, actualChild, actualParent))
                        .add(keySequence,
                                normalizeIdentifier(childColumn, dbType),
                                normalizeIdentifier(parentColumn, dbType),
                                resultSet.getShort("UPDATE_RULE"),
                                resultSet.getShort("DELETE_RULE"),
                                resultSet.getShort("DEFERRABILITY"));
            }
        }
        List<TargetForeignKey> result = new ArrayList<>();
        for (TargetForeignKeyBuilder builder : builders.values()) {
            result.add(builder.build());
        }
        return result;
    }

    private boolean isEquivalent(ProjectDependencyPlanner.ForeignKeyRelation source,
                                 TargetEndpoint expectedChild,
                                 TargetEndpoint expectedParent,
                                 TargetForeignKey target,
                                 String dbType) {
        if (!expectedChild.equals(target.child) || !expectedParent.equals(target.parent)
                || source.getUpdateRule() != target.updateRule
                || source.getDeleteRule() != target.deleteRule
                || source.getDeferrability() != target.deferrability
                || source.getChildColumns().size() != target.childColumns.size()
                || source.getParentColumns().size() != target.parentColumns.size()) {
            return false;
        }
        for (int index = 0; index < source.getChildColumns().size(); index++) {
            if (!normalizeIdentifier(source.getChildColumns().get(index), dbType)
                    .equals(target.childColumns.get(index))
                    || !normalizeIdentifier(source.getParentColumns().get(index), dbType)
                    .equals(target.parentColumns.get(index))) {
                return false;
            }
        }
        return true;
    }

    private boolean isConstraintActiveAndTrusted(Connection connection, String dbType,
                                                 TargetForeignKey relation)
            throws SQLException {
        if ("MYSQL".equals(dbType)) {
            return true;
        }
        if (isPostgresFamily(dbType)) {
            try (PreparedStatement statement = connection.prepareStatement(
                    POSTGRES_CONSTRAINT_STATE_SQL)) {
                statement.setString(1, relation.child.schema);
                statement.setString(2, relation.child.table);
                statement.setString(3, relation.name);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() && rows.getBoolean("convalidated");
                }
            }
        }
        if ("SQLSERVER".equals(dbType)) {
            try (PreparedStatement statement = connection.prepareStatement(
                    SQL_SERVER_CONSTRAINT_STATE_SQL)) {
                statement.setString(1, relation.child.schema);
                statement.setString(2, relation.child.table);
                statement.setString(3, relation.name);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() && !rows.getBoolean("is_disabled")
                            && !rows.getBoolean("is_not_trusted");
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                ORACLE_CONSTRAINT_STATE_SQL)) {
            statement.setString(1, relation.child.schema);
            statement.setString(2, relation.child.table);
            statement.setString(3, relation.name);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next()
                        && "ENABLED".equalsIgnoreCase(rows.getString("STATUS"))
                        && "VALIDATED".equalsIgnoreCase(rows.getString("VALIDATED"));
            }
        }
    }

    private boolean isMySqlForeignKeyEnforcementEnabled(Connection connection)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT @@SESSION.FOREIGN_KEY_CHECKS");
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                throw new SQLException("MySQL 未返回 FOREIGN_KEY_CHECKS 会话状态");
            }
            return rows.getInt(1) == 1;
        }
    }

    private void requireSupportedTargetType(String dbType) throws SQLException {
        if (!"MYSQL".equals(dbType) && !"POSTGRESQL".equals(dbType)
                && !"HIGHGO".equals(dbType) && !"SQLSERVER".equals(dbType)
                && !"ORACLE".equals(dbType) && !"DAMENG".equals(dbType)) {
            throw new SQLException("不支持验证目标外键状态的数据库类型: " + dbType);
        }
    }

    private String describeSourceRelation(
            ProjectDependencyPlanner.ForeignKeyRelation relation) {
        return relation.getForeignKeyName() + "["
                + qualified(relation.getParentSchema(), relation.getParentTable())
                + "->" + qualified(relation.getChildSchema(), relation.getChildTable()) + "]";
    }

    private void collect(ResultSet rows, String direction, Set<String> relations)
            throws SQLException {
        if (rows == null) {
            throw new SQLException("JDBC 驱动未返回目标端 " + direction + " 外键元数据结果集");
        }
        try (ResultSet resultSet = rows) {
            while (resultSet.next()) {
                String name = trimToNull(resultSet.getString("FK_NAME"));
                String parent = qualified(
                        firstNonBlank(resultSet.getString("PKTABLE_SCHEM"),
                                resultSet.getString("PKTABLE_CAT")),
                        resultSet.getString("PKTABLE_NAME"));
                String child = qualified(
                        firstNonBlank(resultSet.getString("FKTABLE_SCHEM"),
                                resultSet.getString("FKTABLE_CAT")),
                        resultSet.getString("FKTABLE_NAME"));
                relations.add(direction + ":" + (name == null ? "<unnamed>" : name)
                        + "[" + parent + "->" + child + "]");
            }
        }
    }

    private List<String> physicalTableCandidates(String table, String dbType) {
        List<String> candidates = new ArrayList<>();
        String trimmed = table.trim();
        String primary = isPostgresFamily(dbType)
                ? SqlDialectUtil.foldPgCase(trimmed) : trimmed;
        candidates.add(primary);
        if (!primary.equals(trimmed)) {
            candidates.add(trimmed);
        }
        return candidates;
    }

    private String effectiveSchema(Connection connection, String dbType, String schema)
            throws SQLException {
        String result = trimToNull(schema);
        if (result == null) {
            if ("MYSQL".equals(dbType)) {
                result = trimToNull(connection.getCatalog());
            } else {
                try {
                    result = trimToNull(connection.getSchema());
                } catch (SQLFeatureNotSupportedException ignored) {
                    result = null;
                } catch (AbstractMethodError ignored) {
                    result = null;
                }
            }
        }
        if (result != null && isPostgresFamily(dbType)) {
            return SqlDialectUtil.foldPgCase(result);
        }
        return result;
    }

    private String normalizeDbType(String dbType) {
        String normalized = dbType == null ? "" : dbType.trim().toUpperCase(Locale.ROOT)
                .replace("_", "").replace("-", "");
        if ("PG".equals(normalized) || "POSTGRES".equals(normalized)) {
            return "POSTGRESQL";
        }
        if ("MSSQL".equals(normalized)) {
            return "SQLSERVER";
        }
        if ("DM".equals(normalized)) {
            return "DAMENG";
        }
        return normalized;
    }

    private String normalizeIdentifier(String identifier, String dbType) {
        String normalized = trimToNull(identifier);
        if (normalized == null) {
            return "";
        }
        return isPostgresFamily(dbType)
                ? SqlDialectUtil.foldPgCase(normalized) : normalized;
    }

    private boolean isPostgresFamily(String dbType) {
        return "POSTGRESQL".equals(dbType) || "HIGHGO".equals(dbType);
    }

    private String qualified(String schema, String table) {
        String normalizedTable = trimToNull(table);
        if (normalizedTable == null) {
            normalizedTable = "<unknown>";
        }
        String normalizedSchema = trimToNull(schema);
        return normalizedSchema == null ? normalizedTable : normalizedSchema + "." + normalizedTable;
    }

    private String firstNonBlank(String... values) {
        if (values != null) {
            for (String value : values) {
                String normalized = trimToNull(value);
                if (normalized != null) {
                    return normalized;
                }
            }
        }
        return null;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static final class TargetEndpoint {
        private final String schema;
        private final String table;

        private TargetEndpoint(String schema, String table) {
            this.schema = schema;
            this.table = table;
        }

        public String getSchema() {
            return schema;
        }

        public String getTable() {
            return table;
        }

        private String qualifiedName() {
            return schema + "." + table;
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) {
                return true;
            }
            if (!(value instanceof TargetEndpoint)) {
                return false;
            }
            TargetEndpoint other = (TargetEndpoint) value;
            return schema.equals(other.schema) && table.equals(other.table);
        }

        @Override
        public int hashCode() {
            return 31 * schema.hashCode() + table.hashCode();
        }
    }

    public static final class TargetForeignKey {
        private final String name;
        private final TargetEndpoint child;
        private final TargetEndpoint parent;
        private final List<String> childColumns;
        private final List<String> parentColumns;
        private final short updateRule;
        private final short deleteRule;
        private final short deferrability;

        private TargetForeignKey(String name, TargetEndpoint child,
                                 TargetEndpoint parent, List<String> childColumns,
                                 List<String> parentColumns, short updateRule,
                                 short deleteRule, short deferrability) {
            this.name = name;
            this.child = child;
            this.parent = parent;
            this.childColumns = Collections.unmodifiableList(
                    new ArrayList<>(childColumns));
            this.parentColumns = Collections.unmodifiableList(
                    new ArrayList<>(parentColumns));
            this.updateRule = updateRule;
            this.deleteRule = deleteRule;
            this.deferrability = deferrability;
        }

        public String getName() {
            return name;
        }

        public TargetEndpoint getChild() {
            return child;
        }

        public TargetEndpoint getParent() {
            return parent;
        }

        public List<String> getChildColumns() {
            return childColumns;
        }

        public List<String> getParentColumns() {
            return parentColumns;
        }

        public short getUpdateRule() {
            return updateRule;
        }

        public short getDeleteRule() {
            return deleteRule;
        }

        public short getDeferrability() {
            return deferrability;
        }
    }

    private static final class TargetForeignKeyBuilder {
        private final String name;
        private final TargetEndpoint child;
        private final TargetEndpoint parent;
        private final Map<Integer, ColumnPair> columns = new LinkedHashMap<>();
        private Short updateRule;
        private Short deleteRule;
        private Short deferrability;

        private TargetForeignKeyBuilder(String name, TargetEndpoint child,
                                        TargetEndpoint parent) {
            this.name = name;
            this.child = child;
            this.parent = parent;
        }

        private void add(int sequence, String childColumn, String parentColumn,
                         short rowUpdateRule, short rowDeleteRule,
                         short rowDeferrability) throws SQLException {
            if (columns.put(sequence, new ColumnPair(childColumn, parentColumn)) != null) {
                throw new SQLException("目标外键 " + name + " 的 KEY_SEQ 重复: " + sequence);
            }
            if (updateRule == null) {
                updateRule = rowUpdateRule;
                deleteRule = rowDeleteRule;
                deferrability = rowDeferrability;
            } else if (updateRule.shortValue() != rowUpdateRule
                    || deleteRule.shortValue() != rowDeleteRule
                    || deferrability.shortValue() != rowDeferrability) {
                throw new SQLException("目标复合外键 " + name + " 的规则元数据不一致");
            }
        }

        private TargetForeignKey build() throws SQLException {
            List<String> childColumns = new ArrayList<>();
            List<String> parentColumns = new ArrayList<>();
            int expectedSequence = 1;
            List<Integer> sequences = new ArrayList<>(columns.keySet());
            Collections.sort(sequences);
            for (Integer sequence : sequences) {
                if (sequence != expectedSequence) {
                    throw new SQLException("目标外键 " + name
                            + " 的 KEY_SEQ 不连续，期望 " + expectedSequence
                            + "，实际 " + sequence);
                }
                ColumnPair pair = columns.get(sequence);
                childColumns.add(pair.childColumn);
                parentColumns.add(pair.parentColumn);
                expectedSequence++;
            }
            return new TargetForeignKey(name, child, parent, childColumns, parentColumns,
                    updateRule, deleteRule, deferrability);
        }
    }

    private static final class ColumnPair {
        private final String childColumn;
        private final String parentColumn;

        private ColumnPair(String childColumn, String parentColumn) {
            this.childColumn = childColumn;
            this.parentColumn = parentColumn;
        }
    }
}
