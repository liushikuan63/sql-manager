package com.sqlmanager.service;

import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.entity.MigrationTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 延迟外键约束安装器（deferred constraint installation）。
 *
 * <p>结构迁移在建表阶段不生成外键，等强关联任务组的全部数据装载完成后再统一补建并校验。
 * 这样做的原因有三个：</p>
 * <ol>
 *   <li>当前 DDL 生成器只会输出列、主键和二级索引，不会输出外键。若不补建，结构迁移会
 *       静默丢失源端全部外键；</li>
 *   <li>循环依赖与自引用外键在“边建表边加约束”的顺序下无法成立，而延迟到最后统一补建后
 *       所有行都已就位，{@code ADD CONSTRAINT} 的校验可以一次通过；</li>
 *   <li>补建是幂等的：目标端已存在等价约束时跳过，因此重跑或断点续跑不会重复建约束。</li>
 * </ol>
 *
 * <p>无法在目标方言中保持源语义时（例如 Oracle/达梦不支持 {@code ON UPDATE}、MySQL 不支持
 * {@code ON DELETE SET DEFAULT}、MySQL/SQL Server 不支持可延迟约束），安装器会抛出带约束名
 * 的异常而不是静默降级，避免产生“看起来迁移成功但语义已经改变”的库。</p>
 */
@Slf4j
@Component
public class TargetConstraintInstaller {

    private static final int MAX_NAME_ATTEMPTS = 100;

    /** 约束名后缀预留位，保证截断后仍能追加 "_99" 之类的唯一化后缀。 */
    private static final int NAME_SUFFIX_RESERVE = 4;

    @Autowired
    private TargetForeignKeyInspector targetForeignKeyInspector = new TargetForeignKeyInspector();

    /**
     * 为一组强关联任务补建目标端外键约束。
     *
     * @param connection 目标库连接（调用方负责关闭）
     * @param dbType     目标库类型
     * @param relations  源端外键关系，child/parent 任务 ID 必须能在 {@code tasks} 中解析
     * @param tasks      本次任务组的全部任务，用于把源端表名映射到目标端表名
     * @return 本次补建、跳过与去重的明细
     */
    public InstallResult install(Connection connection, String dbType,
                                 List<ProjectDependencyPlanner.ForeignKeyRelation> relations,
                                 Collection<MigrationTask> tasks) throws SQLException {
        InstallResult result = new InstallResult();
        if (relations == null || relations.isEmpty()) {
            return result;
        }
        if (connection == null) {
            throw new SQLException("目标连接为空，无法补建外键约束");
        }
        String normalizedType = normalizeDbType(dbType);
        requireSupportedTargetType(normalizedType);
        Map<Long, MigrationTask> tasksById = indexTasks(tasks);
        if ("MYSQL".equals(normalizedType) && !isMySqlForeignKeyEnforcementEnabled(connection)) {
            throw new SQLException("MySQL 会话 FOREIGN_KEY_CHECKS=0，拒绝补建未经校验的外键约束");
        }

        Set<String> plannedNames = new LinkedHashSet<>();
        Set<String> handledRelations = new LinkedHashSet<>();
        for (ProjectDependencyPlanner.ForeignKeyRelation relation : relations) {
            if (relation == null) {
                throw new SQLException("外键补建输入包含空关系");
            }
            String label = describe(relation);
            MigrationTask child = tasksById.get(relation.getChildTaskId());
            MigrationTask parent = tasksById.get(relation.getParentTaskId());
            if (child == null || parent == null) {
                throw new SQLException("外键 " + label + " 缺少目标任务映射，无法补建约束");
            }
            String childTable = trimToNull(child.getDestTable());
            String parentTable = trimToNull(parent.getDestTable());
            if (childTable == null || parentTable == null) {
                throw new SQLException("外键 " + label + " 的目标表名为空，无法补建约束");
            }
            String childSchema = targetForeignKeyInspector.resolveSchema(
                    connection, normalizedType, child.getDestSchema());
            String parentSchema = targetForeignKeyInspector.resolveSchema(
                    connection, normalizedType, parent.getDestSchema());
            if (childSchema == null || parentSchema == null) {
                throw new SQLException("外键 " + label + " 的目标 schema 无法解析，无法补建约束");
            }

            String identity = identityKey(normalizedType, childSchema, childTable,
                    relation.getChildColumns(), parentSchema, parentTable,
                    relation.getParentColumns());
            if (!handledRelations.add(identity)) {
                result.duplicateRelations.add(label);
                continue;
            }

            List<TargetForeignKeyInspector.TargetForeignKey> existing =
                    targetForeignKeyInspector.readTargetForeignKeys(
                            connection, normalizedType, childSchema, childTable);
            if (containsEquivalent(existing, normalizedType, childSchema, childTable,
                    parentSchema, parentTable, relation)) {
                result.alreadyPresent.add(label);
                continue;
            }

            Set<String> existingNames = new HashSet<>();
            for (TargetForeignKeyInspector.TargetForeignKey current : existing) {
                existingNames.add(normalizeName(current.getName(), normalizedType));
            }
            String constraintName = chooseConstraintName(
                    baseConstraintName(childTable, relation.getChildColumns(),
                            parentTable, relation.getParentColumns()),
                    normalizedType, existingNames, plannedNames);
            plannedNames.add(normalizeName(constraintName, normalizedType));

            String sql = buildAddForeignKey(normalizedType, constraintName,
                    childSchema, childTable, relation.getChildColumns(),
                    parentSchema, parentTable, relation.getParentColumns(),
                    relation.getUpdateRule(), relation.getDeleteRule(),
                    relation.getDeferrability());
            execute(connection, sql, label);
            result.createdStatements.add(sql);
            result.createdRelations.add(label);
        }
        if (!result.createdStatements.isEmpty()) {
            log.info("延迟外键补建完成: created={}, alreadyPresent={}, duplicate={}",
                    result.createdStatements.size(), result.alreadyPresent.size(),
                    result.duplicateRelations.size());
        }
        return result;
    }

    /**
     * 生成 {@code ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY} 语句。
     * 目标方言无法保持源语义时抛出 {@link SQLException}，由调用方失败关闭。
     */
    static String buildAddForeignKey(String dbType, String constraintName,
                                     String childSchema, String childTable,
                                     List<String> childColumns,
                                     String parentSchema, String parentTable,
                                     List<String> parentColumns,
                                     short updateRule, short deleteRule,
                                     short deferrability) throws SQLException {
        if (childColumns == null || childColumns.isEmpty()
                || parentColumns == null || parentColumns.isEmpty()) {
            throw new SQLException("外键 " + constraintName + " 的列列表为空，无法生成约束语句");
        }
        if (childColumns.size() != parentColumns.size()) {
            throw new SQLException("外键 " + constraintName
                    + " 的子父列数量不一致，无法生成约束语句");
        }
        StringBuilder sql = new StringBuilder();
        sql.append("ALTER TABLE ")
                .append(SqlDialectUtil.quoteTableName(childSchema, childTable, dbType))
                .append(" ADD CONSTRAINT ")
                .append(SqlDialectUtil.quoteIdentifier(constraintName, dbType))
                .append(" FOREIGN KEY (")
                .append(joinQuoted(childColumns, dbType))
                .append(") REFERENCES ")
                .append(SqlDialectUtil.quoteTableName(parentSchema, parentTable, dbType))
                .append(" (")
                .append(joinQuoted(parentColumns, dbType))
                .append(")");
        String onUpdate = renderReferentialAction(updateRule, dbType, true, constraintName);
        if (onUpdate != null) {
            sql.append(" ON UPDATE ").append(onUpdate);
        }
        String onDelete = renderReferentialAction(deleteRule, dbType, false, constraintName);
        if (onDelete != null) {
            sql.append(" ON DELETE ").append(onDelete);
        }
        String deferred = renderDeferrability(deferrability, dbType, constraintName);
        if (deferred != null) {
            sql.append(' ').append(deferred);
        }
        return sql.toString();
    }

    private static String renderReferentialAction(short rule, String dbType,
                                                  boolean updateClause,
                                                  String constraintName) throws SQLException {
        String action;
        switch (rule) {
            case DatabaseMetaData.importedKeyCascade:
                action = "CASCADE";
                break;
            case DatabaseMetaData.importedKeyRestrict:
                action = "RESTRICT";
                break;
            case DatabaseMetaData.importedKeySetNull:
                action = "SET NULL";
                break;
            case DatabaseMetaData.importedKeyNoAction:
                action = "NO ACTION";
                break;
            case DatabaseMetaData.importedKeySetDefault:
                action = "SET DEFAULT";
                break;
            default:
                throw new SQLException("外键 " + constraintName
                        + " 携带未知引用动作常量: " + rule);
        }
        String clause = updateClause ? "ON UPDATE " : "ON DELETE ";
        if (isOracleFamily(dbType)) {
            // Oracle/达梦没有 ON UPDATE 子句，且不使用 RESTRICT 关键字（默认即 NO ACTION 语义）
            if (updateClause) {
                if ("NO ACTION".equals(action)) {
                    return null;
                }
                throw new SQLException("外键 " + constraintName + " 需要 " + clause + action
                        + "，但目标方言 " + dbType + " 不支持该子句，无法保持源外键语义");
            }
            if ("NO ACTION".equals(action) || "RESTRICT".equals(action)) {
                return null;
            }
            if ("SET DEFAULT".equals(action)) {
                throw new SQLException("外键 " + constraintName + " 需要 " + clause + action
                        + "，但目标方言 " + dbType + " 不支持该动作，无法保持源外键语义");
            }
            return action;
        }
        if ("MYSQL".equals(dbType)) {
            if ("SET DEFAULT".equals(action)) {
                throw new SQLException("外键 " + constraintName + " 需要 " + clause + action
                        + "，但 MySQL 不支持该动作，无法保持源外键语义");
            }
            return action;
        }
        if ("SQLSERVER".equals(dbType) && "RESTRICT".equals(action)) {
            // SQL Server 没有 RESTRICT 关键字，NO ACTION 语义等价
            return "NO ACTION";
        }
        return action;
    }

    private static String renderDeferrability(short deferrability, String dbType,
                                              String constraintName) throws SQLException {
        boolean deferrableRequired = deferrability == DatabaseMetaData.importedKeyInitiallyDeferred
                || deferrability == DatabaseMetaData.importedKeyInitiallyImmediate;
        if (deferrableRequired) {
            if ("POSTGRESQL".equals(dbType) || "HIGHGO".equals(dbType)) {
                return deferrability == DatabaseMetaData.importedKeyInitiallyDeferred
                        ? "DEFERRABLE INITIALLY DEFERRED" : "DEFERRABLE INITIALLY IMMEDIATE";
            }
            if ("ORACLE".equals(dbType)) {
                return deferrability == DatabaseMetaData.importedKeyInitiallyDeferred
                        ? "DEFERRABLE INITIALLY DEFERRED" : "DEFERRABLE INITIALLY IMMEDIATE";
            }
            throw new SQLException("外键 " + constraintName + " 在源端是可延迟约束，但目标方言 "
                    + dbType + " 不支持可延迟外键，无法保持源外键语义");
        }
        return null;
    }

    private boolean containsEquivalent(
            List<TargetForeignKeyInspector.TargetForeignKey> existing, String dbType,
            String childSchema, String childTable, String parentSchema, String parentTable,
            ProjectDependencyPlanner.ForeignKeyRelation relation) {
        for (TargetForeignKeyInspector.TargetForeignKey current : existing) {
            if (!nameEquals(current.getChild().getSchema(), childSchema, dbType)
                    || !nameEquals(current.getChild().getTable(), childTable, dbType)
                    || !nameEquals(current.getParent().getSchema(), parentSchema, dbType)
                    || !nameEquals(current.getParent().getTable(), parentTable, dbType)
                    || current.getUpdateRule() != relation.getUpdateRule()
                    || current.getDeleteRule() != relation.getDeleteRule()
                    || current.getDeferrability() != relation.getDeferrability()
                    || current.getChildColumns().size() != relation.getChildColumns().size()
                    || current.getParentColumns().size() != relation.getParentColumns().size()) {
                continue;
            }
            boolean matches = true;
            for (int index = 0; index < relation.getChildColumns().size(); index++) {
                if (!nameEquals(current.getChildColumns().get(index),
                        relation.getChildColumns().get(index), dbType)
                        || !nameEquals(current.getParentColumns().get(index),
                        relation.getParentColumns().get(index), dbType)) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return true;
            }
        }
        return false;
    }

    private String chooseConstraintName(String base, String dbType,
                                        Set<String> existingNames,
                                        Set<String> plannedNames) throws SQLException {
        int limit = identifierLimit(dbType);
        int prefixLimit = Math.max(1, limit - NAME_SUFFIX_RESERVE);
        String prefix = base.length() > prefixLimit ? base.substring(0, prefixLimit) : base;
        for (int index = 1; index <= MAX_NAME_ATTEMPTS; index++) {
            String candidate = index == 1 ? prefix : prefix + "_" + index;
            if (candidate.length() > limit) {
                candidate = candidate.substring(0, limit);
            }
            String key = normalizeName(candidate, dbType);
            if (!existingNames.contains(key) && !plannedNames.contains(key)) {
                return candidate;
            }
        }
        throw new SQLException("无法为目标外键生成唯一约束名: " + base);
    }

    private static String baseConstraintName(String childTable, List<String> childColumns,
                                             String parentTable, List<String> parentColumns) {
        String identity = childTable + "|" + String.join(",", childColumns)
                + "->" + parentTable + "|" + String.join(",", parentColumns);
        String digest = Integer.toHexString(identity.hashCode());
        return sanitize(childTable) + "_" + sanitize(String.join("_", childColumns))
                + "_fk_" + digest;
    }

    private static int identifierLimit(String dbType) {
        if ("ORACLE".equals(dbType)) {
            // Oracle 12.2 之前限制为 30，取保守值以兼容所有受支持版本
            return 30;
        }
        if ("POSTGRESQL".equals(dbType) || "HIGHGO".equals(dbType)) {
            return 63;
        }
        if ("MYSQL".equals(dbType)) {
            return 64;
        }
        return 128;
    }

    private static String sanitize(String value) {
        if (value == null) {
            return "unnamed";
        }
        StringBuilder builder = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            builder.append(Character.isWhitespace(current) ? '_' : current);
        }
        return builder.length() == 0 ? "unnamed" : builder.toString();
    }

    private static String identityKey(String dbType, String childSchema, String childTable,
                                      List<String> childColumns, String parentSchema,
                                      String parentTable, List<String> parentColumns) {
        return normalizeName(childSchema, dbType) + '\u0000'
                + normalizeName(childTable, dbType) + '\u0000'
                + normalizeJoined(childColumns, dbType) + '\u0000'
                + normalizeName(parentSchema, dbType) + '\u0000'
                + normalizeName(parentTable, dbType) + '\u0000'
                + normalizeJoined(parentColumns, dbType);
    }

    private static String normalizeJoined(List<String> values, String dbType) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                builder.append(',');
            }
            builder.append(normalizeName(values.get(index), dbType));
        }
        return builder.toString();
    }

    private static boolean nameEquals(String left, String right, String dbType) {
        return normalizeName(left, dbType).equals(normalizeName(right, dbType));
    }

    private static String normalizeName(String value, String dbType) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            return "";
        }
        return isPostgresFamily(dbType) ? SqlDialectUtil.foldPgCase(trimmed) : trimmed;
    }

    private static String joinQuoted(List<String> identifiers, String dbType) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < identifiers.size(); index++) {
            if (index > 0) {
                builder.append(", ");
            }
            builder.append(SqlDialectUtil.quoteIdentifier(identifiers.get(index), dbType));
        }
        return builder.toString();
    }

    private void execute(Connection connection, String sql, String label) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException error) {
            throw new SQLException("补建外键 " + label + " 失败: " + error.getMessage()
                    + "；语句: " + sql, error);
        }
    }

    private boolean isMySqlForeignKeyEnforcementEnabled(Connection connection)
            throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT @@SESSION.FOREIGN_KEY_CHECKS")) {
            if (!rows.next()) {
                throw new SQLException("MySQL 未返回 FOREIGN_KEY_CHECKS 会话状态");
            }
            return rows.getInt(1) == 1;
        }
    }

    private Map<Long, MigrationTask> indexTasks(Collection<MigrationTask> tasks)
            throws SQLException {
        Map<Long, MigrationTask> result = new HashMap<>();
        if (tasks == null) {
            return result;
        }
        for (MigrationTask task : tasks) {
            if (task == null || task.getId() == null) {
                throw new SQLException("迁移任务缺少 ID，无法解析目标外键");
            }
            MigrationTask previous = result.put(task.getId(), task);
            if (previous != null) {
                throw new SQLException("迁移任务 ID 重复，无法解析目标外键: " + task.getId());
            }
        }
        return result;
    }

    private void requireSupportedTargetType(String dbType) throws SQLException {
        if (!"MYSQL".equals(dbType) && !"POSTGRESQL".equals(dbType)
                && !"HIGHGO".equals(dbType) && !"SQLSERVER".equals(dbType)
                && !"ORACLE".equals(dbType) && !"DAMENG".equals(dbType)) {
            throw new SQLException("不支持补建外键的目标数据库类型: " + dbType);
        }
    }

    private static String normalizeDbType(String dbType) {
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

    private static boolean isPostgresFamily(String dbType) {
        return "POSTGRESQL".equals(dbType) || "HIGHGO".equals(dbType);
    }

    private static boolean isOracleFamily(String dbType) {
        return "ORACLE".equals(dbType) || "DAMENG".equals(dbType);
    }

    private static String describe(ProjectDependencyPlanner.ForeignKeyRelation relation) {
        return relation.getForeignKeyName() + "["
                + displayTable(relation.getParentSchema(), relation.getParentTable())
                + "->" + displayTable(relation.getChildSchema(), relation.getChildTable()) + "]";
    }

    private static String displayTable(String schema, String table) {
        String normalizedSchema = trimToNull(schema);
        return normalizedSchema == null ? table : normalizedSchema + "." + table;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 补建明细：本次执行了哪些语句、跳过了哪些已存在约束、去重了哪些重复关系。 */
    public static final class InstallResult {
        private final List<String> createdStatements = new ArrayList<>();
        private final List<String> createdRelations = new ArrayList<>();
        private final List<String> alreadyPresent = new ArrayList<>();
        private final List<String> duplicateRelations = new ArrayList<>();

        public List<String> getCreatedStatements() {
            return Collections.unmodifiableList(createdStatements);
        }

        public List<String> getCreatedRelations() {
            return Collections.unmodifiableList(createdRelations);
        }

        public List<String> getAlreadyPresent() {
            return Collections.unmodifiableList(alreadyPresent);
        }

        public List<String> getDuplicateRelations() {
            return Collections.unmodifiableList(duplicateRelations);
        }

        public int getCreatedCount() {
            return createdStatements.size();
        }
    }
}
