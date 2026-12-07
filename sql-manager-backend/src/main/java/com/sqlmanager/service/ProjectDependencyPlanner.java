package com.sqlmanager.service;

import com.sqlmanager.entity.MigrationTask;
import com.sqlmanager.engine.migration.MigrationMode;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds a deterministic project-level execution plan from physical foreign keys.
 *
 * <p>The planner follows the same safety model used by Chat2DB's multi-table import:
 * dependencies are resolved before execution, strongly connected components are
 * identified explicitly, and only the condensed acyclic graph is topologically
 * ordered. It never guesses an order for a cycle.</p>
 */
@Component
public class ProjectDependencyPlanner {

    private static final Comparator<MigrationTask> TASK_ORDER = Comparator
            .comparingLong((MigrationTask task) -> task.getTotalRows() != null && task.getTotalRows() > 0
                    ? task.getTotalRows() : Long.MAX_VALUE)
            .thenComparingLong(task -> task.getId() == null ? Long.MAX_VALUE : task.getId());

    /**
     * Resolves imported keys for selected child tasks and plans the selected execution set.
     * All project tasks are supplied so an unselected parent can be verified as completed.
     */
    public DependencyPlan inspect(Connection connection, String dbType,
                                  List<MigrationTask> projectTasks, Set<Long> selectedTaskIds)
            throws SQLException {
        return inspect(connection, dbType, projectTasks, selectedTaskIds, false);
    }

    /** Reads structure-only foreign keys too, for explicit post-migration constraint installation. */
    public DependencyPlan inspectConstraints(Connection connection, String dbType,
                                             List<MigrationTask> projectTasks, Set<Long> selectedTaskIds)
            throws SQLException {
        return inspect(connection, dbType, projectTasks, selectedTaskIds, true);
    }

    private DependencyPlan inspect(Connection connection, String dbType,
                                   List<MigrationTask> projectTasks, Set<Long> selectedTaskIds,
                                   boolean constraintsOnly) throws SQLException {
        if (connection == null) {
            throw new SQLException("源数据库连接为空，无法分析表依赖");
        }
        if (projectTasks == null || projectTasks.isEmpty()
                || selectedTaskIds == null || selectedTaskIds.isEmpty()) {
            return DependencyPlan.empty();
        }

        String normalizedDbType = normalize(dbType);
        String defaultNamespace = resolveDefaultNamespace(connection, normalizedDbType);
        Map<String, List<MigrationTask>> tasksByTable = indexTasks(projectTasks, defaultNamespace);
        List<MigrationTask> selectedTasks = new ArrayList<>();
        for (MigrationTask task : projectTasks) {
            if (task != null && task.getId() != null && selectedTaskIds.contains(task.getId())) {
                selectedTasks.add(task);
            }
        }
        selectedTasks.sort(TASK_ORDER);
        if (selectedTasks.isEmpty()) {
            return DependencyPlan.empty();
        }

        DatabaseMetaData metadata = connection.getMetaData();
        Map<Long, Set<Long>> selectedEdges = new LinkedHashMap<>();
        Map<Long, Set<Long>> prerequisites = new LinkedHashMap<>();
        Set<String> externalParents = new LinkedHashSet<>();
        Set<Long> partialParentTaskIds = new LinkedHashSet<>();
        Set<String> physicalRelations = new LinkedHashSet<>();
        Set<Long> structureRelatedTaskIds = new LinkedHashSet<>();
        List<ForeignKeyRelation> foreignKeyRelations = new ArrayList<>();
        for (MigrationTask task : selectedTasks) {
            selectedEdges.put(task.getId(), new LinkedHashSet<>());
            prerequisites.put(task.getId(), new LinkedHashSet<>());
        }

        String catalog = isMySql(normalizedDbType) ? null : trimToNull(connection.getCatalog());
        for (MigrationTask child : selectedTasks) {
            boolean dataChild = migratesData(child);
            boolean structureTask = migratesStructure(child);
            Set<String> resolvedForChild = new HashSet<>();
            String childNamespace = effectiveNamespace(child, defaultNamespace);
            String metadataCatalog = isMySql(normalizedDbType) ? childNamespace : catalog;
            String metadataSchema = isMySql(normalizedDbType) ? null : childNamespace;
            ResultSet importedKeys = metadata.getImportedKeys(metadataCatalog, metadataSchema, child.getSrcTable());
            if (importedKeys == null) {
                throw new SQLException("JDBC 驱动未返回外键元数据结果集: "
                        + displayTable(childNamespace, child.getSrcTable()));
            }
            Map<String, ForeignKeyBuilder> importedRelations = new LinkedHashMap<>();
            try (ResultSet rows = importedKeys) {
                while (rows.next()) {
                    String parentTable = trimToNull(rows.getString("PKTABLE_NAME"));
                    if (parentTable == null) {
                        continue;
                    }
                    String parentNamespace = isMySql(normalizedDbType)
                            ? firstNonBlank(rows.getString("PKTABLE_CAT"), rows.getString("PKTABLE_SCHEM"),
                                    childNamespace)
                            : firstNonBlank(rows.getString("PKTABLE_SCHEM"), childNamespace);
                    String parentKey = tableKey(parentNamespace, parentTable);
                    String childKey = tableKey(childNamespace, child.getSrcTable());
                    String foreignKeyName = trimToNull(rows.getString("FK_NAME"));
                    physicalRelations.add(physicalRelationKey(
                            parentKey, childKey, foreignKeyName));
                    if (structureTask) {
                        structureRelatedTaskIds.add(child.getId());
                    }
                    if (!dataChild && !constraintsOnly) {
                        resolveUniqueParentTask(tasksByTable.get(parentKey),
                                parentNamespace, parentTable);
                        continue;
                    }
                    if (foreignKeyName == null) {
                        throw new SQLException("外键元数据缺少 FK_NAME，无法安全聚合复合外键: "
                                + displayTable(childNamespace, child.getSrcTable())
                                + " -> " + displayTable(parentNamespace, parentTable));
                    }
                    String childColumn = trimToNull(rows.getString("FKCOLUMN_NAME"));
                    String parentColumn = trimToNull(rows.getString("PKCOLUMN_NAME"));
                    int keySequence = rows.getShort("KEY_SEQ");
                    if (childColumn == null || parentColumn == null || keySequence <= 0) {
                        throw new SQLException("外键列元数据不完整，无法安全建立依赖: "
                                + displayTable(childNamespace, child.getSrcTable())
                                + " foreignKey=" + foreignKeyName);
                    }
                    String relationKey = foreignKeyName + '\u0000' + parentKey + '\u0000' + childKey;
                    importedRelations.computeIfAbsent(relationKey, ignored ->
                                    new ForeignKeyBuilder(foreignKeyName, child.getId(),
                                            childNamespace, child.getSrcTable(),
                                            parentNamespace, parentTable))
                            .add(keySequence, childColumn, parentColumn,
                                    rows.getShort("UPDATE_RULE"),
                                    rows.getShort("DELETE_RULE"),
                                    rows.getShort("DEFERRABILITY"));
                }
            }

            for (ForeignKeyBuilder relation : importedRelations.values()) {
                String parentKey = tableKey(relation.parentSchema, relation.parentTable);
                MigrationTask parent = resolveUniqueParentTask(
                        tasksByTable.get(parentKey), relation.parentSchema, relation.parentTable);
                Long parentTaskId = parent == null ? null : parent.getId();
                foreignKeyRelations.add(relation.build(parentTaskId));
                if (parent == null) {
                    externalParents.add(displayTable(relation.parentSchema, relation.parentTable));
                    continue;
                }
                if (!resolvedForChild.add(parentKey)) {
                    continue;
                }
                if (dataChild && !coversFullSourceData(parent)) {
                    partialParentTaskIds.add(parentTaskId);
                }
                prerequisites.get(child.getId()).add(parentTaskId);
                if (selectedTaskIds.contains(parentTaskId)) {
                    selectedEdges.get(parentTaskId).add(child.getId());
                }
            }

            if (structureTask) {
                ResultSet exportedKeys = metadata.getExportedKeys(
                        metadataCatalog, metadataSchema, child.getSrcTable());
                if (exportedKeys == null) {
                    throw new SQLException("JDBC 驱动未返回被引用外键元数据结果集: "
                            + displayTable(childNamespace, child.getSrcTable()));
                }
                try (ResultSet rows = exportedKeys) {
                    while (rows.next()) {
                        structureRelatedTaskIds.add(child.getId());
                        String exportedParentNamespace = isMySql(normalizedDbType)
                                ? firstNonBlank(rows.getString("PKTABLE_CAT"),
                                        rows.getString("PKTABLE_SCHEM"), childNamespace)
                                : firstNonBlank(rows.getString("PKTABLE_SCHEM"), childNamespace);
                        String exportedParentTable = firstNonBlank(
                                rows.getString("PKTABLE_NAME"), child.getSrcTable());
                        String exportedChildNamespace = isMySql(normalizedDbType)
                                ? firstNonBlank(rows.getString("FKTABLE_CAT"),
                                        rows.getString("FKTABLE_SCHEM"), childNamespace)
                                : firstNonBlank(rows.getString("FKTABLE_SCHEM"), childNamespace);
                        String exportedChildTable = rows.getString("FKTABLE_NAME");
                        String exportedParentKey = tableKey(
                                exportedParentNamespace, exportedParentTable);
                        resolveUniqueParentTask(tasksByTable.get(exportedParentKey),
                                exportedParentNamespace, exportedParentTable);
                        physicalRelations.add(physicalRelationKey(
                                exportedParentKey,
                                tableKey(exportedChildNamespace, exportedChildTable),
                                trimToNull(rows.getString("FK_NAME"))));
                    }
                }
            }
        }

        List<List<Long>> components = stronglyConnectedComponents(selectedEdges);
        List<List<MigrationTask>> cycles = cyclicComponents(components, selectedEdges, projectTasks);
        List<List<MigrationTask>> deferredCycles = new ArrayList<>();
        List<List<MigrationTask>> blockingCycles = new ArrayList<>();
        for (List<MigrationTask> cycle : cycles) {
            if (canDeferConstraints(cycle)) {
                deferredCycles.add(cycle);
            } else {
                blockingCycles.add(cycle);
            }
        }
        Map<Long, Set<Long>> effectivePrerequisites =
                effectivePrerequisites(prerequisites, deferredCycles);
        List<MigrationTask> ordered = blockingCycles.isEmpty()
                ? condensedOrder(selectedTasks, selectedEdges, components)
                : Collections.emptyList();

        Set<Long> blockedByUnselected = new LinkedHashSet<>();
        Map<Long, MigrationTask> tasksById = byId(projectTasks);
        for (MigrationTask child : selectedTasks) {
            for (Long parentId : prerequisites.get(child.getId())) {
                if (selectedTaskIds.contains(parentId)) {
                    continue;
                }
                MigrationTask parent = tasksById.get(parentId);
                if (parent == null || parent.getStatus() == null || parent.getStatus() != 3) {
                    blockedByUnselected.add(parentId);
                }
            }
        }

        return new DependencyPlan(ordered, effectivePrerequisites, blockingCycles,
                deferredCycles, externalParents, blockedByUnselected, partialParentTaskIds,
                physicalRelations.size(), structureRelatedTaskIds, foreignKeyRelations);
    }

    private MigrationTask resolveUniqueParentTask(List<MigrationTask> parents,
                                                  String parentNamespace,
                                                  String parentTable) throws SQLException {
        if (parents == null || parents.isEmpty()) {
            return null;
        }
        if (parents.size() > 1) {
            List<Long> taskIds = new ArrayList<>();
            for (MigrationTask parent : parents) {
                taskIds.add(parent == null ? null : parent.getId());
            }
            taskIds.sort(Comparator.nullsLast(Long::compareTo));
            throw new SQLException("源表 " + displayTable(parentNamespace, parentTable)
                    + " 对应多个迁移任务，无法唯一确定外键父任务: taskIds=" + taskIds);
        }
        MigrationTask parent = parents.get(0);
        if (parent == null || parent.getId() == null) {
            throw new SQLException("源表 " + displayTable(parentNamespace, parentTable)
                    + " 对应的外键父任务缺少任务 ID");
        }
        return parent;
    }

    private static String physicalRelationKey(String parentKey, String childKey,
                                              String foreignKeyName) {
        return parentKey + "->" + childKey + '#' + exactIdentifier(foreignKeyName);
    }

    private Map<String, List<MigrationTask>> indexTasks(List<MigrationTask> tasks, String defaultNamespace) {
        Map<String, List<MigrationTask>> result = new LinkedHashMap<>();
        for (MigrationTask task : tasks) {
            if (task == null || isBlank(task.getSrcTable())) {
                continue;
            }
            String key = tableKey(effectiveNamespace(task, defaultNamespace), task.getSrcTable());
            result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(task);
        }
        return result;
    }

    private Map<Long, MigrationTask> byId(List<MigrationTask> tasks) {
        Map<Long, MigrationTask> result = new HashMap<>();
        for (MigrationTask task : tasks) {
            if (task != null && task.getId() != null) {
                result.put(task.getId(), task);
            }
        }
        return result;
    }

    /**
     * Orders the selected tasks by topologically sorting the condensed graph, so a
     * deferrable strongly connected component is emitted as one contiguous block.
     * Members inside a block are ordered deterministically, and the block itself is
     * released only after every component that references it has been emitted.
     */
    private List<MigrationTask> condensedOrder(List<MigrationTask> selected,
                                               Map<Long, Set<Long>> edges,
                                               List<List<Long>> components) {
        Map<Long, Integer> componentOf = new HashMap<>();
        for (int index = 0; index < components.size(); index++) {
            for (Long node : components.get(index)) {
                componentOf.put(node, index);
            }
        }
        Map<Integer, Set<Integer>> componentEdges = new LinkedHashMap<>();
        Map<Integer, Integer> indegree = new HashMap<>();
        for (int index = 0; index < components.size(); index++) {
            componentEdges.put(index, new LinkedHashSet<Integer>());
            indegree.put(index, 0);
        }
        for (Map.Entry<Long, Set<Long>> entry : edges.entrySet()) {
            Integer from = componentOf.get(entry.getKey());
            if (from == null) {
                continue;
            }
            for (Long child : entry.getValue()) {
                Integer to = componentOf.get(child);
                if (to == null || to.equals(from)) {
                    continue;
                }
                if (componentEdges.get(from).add(to)) {
                    indegree.put(to, indegree.get(to) + 1);
                }
            }
        }

        Map<Long, MigrationTask> tasks = byId(selected);
        Map<Integer, MigrationTask> componentHead = new HashMap<>();
        for (int index = 0; index < components.size(); index++) {
            MigrationTask head = null;
            for (Long node : components.get(index)) {
                MigrationTask member = tasks.get(node);
                if (member == null) {
                    continue;
                }
                if (head == null || TASK_ORDER.compare(member, head) < 0) {
                    head = member;
                }
            }
            componentHead.put(index, head);
        }
        List<Integer> ready = new ArrayList<>();
        for (Map.Entry<Integer, Integer> entry : indegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.add(entry.getKey());
            }
        }
        List<MigrationTask> result = new ArrayList<>();
        while (!ready.isEmpty()) {
            // Keep the historical "smallest table first" release policy: a component
            // is released according to its own best member, which makes the
            // acyclic case behave exactly as the previous task-level ordering.
            ready.sort(Comparator.comparing(
                    (Integer value) -> componentHead.get(value), TASK_ORDER));
            Integer current = ready.remove(0);
            List<MigrationTask> members = new ArrayList<>();
            for (Long node : components.get(current)) {
                MigrationTask task = tasks.get(node);
                if (task != null) {
                    members.add(task);
                }
            }
            members.sort(TASK_ORDER);
            result.addAll(members);
            for (Integer child : componentEdges.get(current)) {
                int remaining = indegree.get(child) - 1;
                indegree.put(child, remaining);
                if (remaining == 0) {
                    ready.add(child);
                }
            }
        }
        if (result.size() != selected.size()) {
            throw new IllegalStateException("外键依赖图无法完成压缩拓扑排序");
        }
        return result;
    }

    /**
     * A cyclic component is deferrable only when every member builds its own target
     * structure. Foreign keys are then added after the whole component has been
     * loaded and validated in one pass. A data-only member keeps a pre-existing
     * target constraint that cannot be deferred, so such a cycle stays rejected.
     */
    private static boolean canDeferConstraints(List<MigrationTask> cycle) {
        if (cycle == null || cycle.isEmpty()) {
            return false;
        }
        for (MigrationTask task : cycle) {
            if (task == null || !migratesStructure(task)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Drops intra-component prerequisite edges of deferrable cycles. The completion
     * barrier cannot be satisfied for a cycle without self-deadlocking, and the
     * deferred foreign key replaces it: every member may load independently because
     * the constraint is absent until the whole group has finished.
     */
    private static Map<Long, Set<Long>> effectivePrerequisites(
            Map<Long, Set<Long>> prerequisites, List<List<MigrationTask>> deferredCycles) {
        Map<Long, Set<Long>> result = new LinkedHashMap<>();
        for (Map.Entry<Long, Set<Long>> entry : prerequisites.entrySet()) {
            result.put(entry.getKey(), new LinkedHashSet<>(entry.getValue()));
        }
        for (List<MigrationTask> cycle : deferredCycles) {
            Set<Long> members = new LinkedHashSet<>();
            for (MigrationTask task : cycle) {
                if (task != null && task.getId() != null) {
                    members.add(task.getId());
                }
            }
            for (Long member : members) {
                Set<Long> parents = result.get(member);
                if (parents != null) {
                    parents.removeAll(members);
                }
            }
        }
        return result;
    }

    private List<List<Long>> stronglyConnectedComponents(Map<Long, Set<Long>> graph) {
        Tarjan tarjan = new Tarjan(graph);
        List<Long> nodes = new ArrayList<>(graph.keySet());
        Collections.sort(nodes);
        for (Long node : nodes) {
            if (!tarjan.indexes.containsKey(node)) {
                tarjan.visit(node);
            }
        }
        tarjan.components.sort(Comparator.comparingLong(component -> component.get(0)));
        return tarjan.components;
    }

    private List<List<MigrationTask>> cyclicComponents(List<List<Long>> components,
                                                       Map<Long, Set<Long>> graph,
                                                       List<MigrationTask> tasks) {
        Map<Long, MigrationTask> taskIndex = byId(tasks);
        List<List<MigrationTask>> result = new ArrayList<>();
        for (List<Long> component : components) {
            boolean selfReference = component.size() == 1
                    && graph.get(component.get(0)).contains(component.get(0));
            if (component.size() <= 1 && !selfReference) {
                continue;
            }
            List<MigrationTask> cycle = new ArrayList<>();
            for (Long taskId : component) {
                cycle.add(taskIndex.get(taskId));
            }
            cycle.sort(Comparator.comparingLong(MigrationTask::getId));
            result.add(Collections.unmodifiableList(cycle));
        }
        return result;
    }

    private String resolveDefaultNamespace(Connection connection, String dbType) throws SQLException {
        String namespace;
        if (isMySql(dbType)) {
            namespace = trimToNull(connection.getCatalog());
        } else {
            try {
                namespace = trimToNull(connection.getSchema());
            } catch (SQLFeatureNotSupportedException ignored) {
                namespace = null;
            } catch (AbstractMethodError ignored) {
                namespace = null;
            }
            if (namespace == null && "ORACLE".equals(dbType)) {
                namespace = trimToNull(connection.getMetaData().getUserName());
            }
        }
        return namespace;
    }

    private String effectiveNamespace(MigrationTask task, String defaultNamespace) {
        return firstNonBlank(task.getSrcSchema(), defaultNamespace);
    }

    private static String tableKey(String namespace, String table) {
        // Metadata table names can be quoted and case-sensitive. Exact, trimmed
        // identity fails closed on a spelling mismatch instead of conflating
        // PostgreSQL "Foo" with "foo" or case-sensitive MySQL tables.
        return exactIdentifier(namespace) + '\u0000' + exactIdentifier(table);
    }

    private static String exactIdentifier(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean coversFullSourceData(MigrationTask task) {
        return migratesData(task)
                && isBlank(task.getWhereCondition())
                && isBlank(task.getTimeStart())
                && isBlank(task.getTimeEnd());
    }

    private static boolean migratesData(MigrationTask task) {
        try {
            return MigrationMode.migratesData(task.getMigrateMode());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("任务 " + task.getId() + " 的" + e.getMessage(), e);
        }
    }

    private static boolean migratesStructure(MigrationTask task) {
        try {
            return MigrationMode.migratesStructure(task.getMigrateMode());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("任务 " + task.getId() + " 的" + e.getMessage(), e);
        }
    }

    private static String displayTable(String namespace, String table) {
        return isBlank(namespace) ? table : namespace + "." + table;
    }

    private static boolean isMySql(String dbType) {
        return "MYSQL".equals(dbType);
    }

    private static String firstNonBlank(String... values) {
        if (values != null) {
            for (String value : values) {
                if (!isBlank(value)) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String trimToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static final class ForeignKeyBuilder {
        private final String foreignKeyName;
        private final Long childTaskId;
        private final String childSchema;
        private final String childTable;
        private final String parentSchema;
        private final String parentTable;
        private final Map<Integer, ColumnPair> columns = new java.util.TreeMap<>();
        private Short updateRule;
        private Short deleteRule;
        private Short deferrability;

        private ForeignKeyBuilder(String foreignKeyName, Long childTaskId,
                                  String childSchema, String childTable,
                                  String parentSchema, String parentTable) {
            this.foreignKeyName = foreignKeyName;
            this.childTaskId = childTaskId;
            this.childSchema = childSchema;
            this.childTable = childTable;
            this.parentSchema = parentSchema;
            this.parentTable = parentTable;
        }

        private void add(int keySequence, String childColumn, String parentColumn,
                         short rowUpdateRule, short rowDeleteRule, short rowDeferrability)
                throws SQLException {
            if (updateRule == null) {
                updateRule = rowUpdateRule;
                deleteRule = rowDeleteRule;
                deferrability = rowDeferrability;
            } else if (updateRule != rowUpdateRule || deleteRule != rowDeleteRule
                    || deferrability != rowDeferrability) {
                throw new SQLException("复合外键 " + foreignKeyName
                        + " 各列的 UPDATE_RULE、DELETE_RULE 或 DEFERRABILITY 不一致");
            }
            if (columns.putIfAbsent(keySequence,
                    new ColumnPair(childColumn, parentColumn)) != null) {
                throw new SQLException("外键 " + foreignKeyName
                        + " 的 KEY_SEQ 重复: " + keySequence);
            }
        }

        private ForeignKeyRelation build(Long parentTaskId) throws SQLException {
            List<String> childColumns = new ArrayList<>();
            List<String> parentColumns = new ArrayList<>();
            int expectedSequence = 1;
            for (Map.Entry<Integer, ColumnPair> entry : columns.entrySet()) {
                if (entry.getKey() != expectedSequence) {
                    throw new SQLException("外键 " + foreignKeyName
                            + " 的 KEY_SEQ 不连续，期望 " + expectedSequence
                            + "，实际 " + entry.getKey());
                }
                childColumns.add(entry.getValue().childColumn);
                parentColumns.add(entry.getValue().parentColumn);
                expectedSequence++;
            }
            return new ForeignKeyRelation(foreignKeyName, childTaskId, parentTaskId,
                    childSchema, childTable, parentSchema, parentTable,
                    childColumns, parentColumns, updateRule, deleteRule, deferrability);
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

    public static final class ForeignKeyRelation {
        private final String foreignKeyName;
        private final Long childTaskId;
        private final Long parentTaskId;
        private final String childSchema;
        private final String childTable;
        private final String parentSchema;
        private final String parentTable;
        private final List<String> childColumns;
        private final List<String> parentColumns;
        private final short updateRule;
        private final short deleteRule;
        private final short deferrability;

        private ForeignKeyRelation(String foreignKeyName, Long childTaskId,
                                   Long parentTaskId, String childSchema,
                                   String childTable, String parentSchema,
                                   String parentTable, List<String> childColumns,
                                   List<String> parentColumns, short updateRule,
                                   short deleteRule, short deferrability) {
            this.foreignKeyName = foreignKeyName;
            this.childTaskId = childTaskId;
            this.parentTaskId = parentTaskId;
            this.childSchema = childSchema;
            this.childTable = childTable;
            this.parentSchema = parentSchema;
            this.parentTable = parentTable;
            this.childColumns = Collections.unmodifiableList(new ArrayList<>(childColumns));
            this.parentColumns = Collections.unmodifiableList(new ArrayList<>(parentColumns));
            this.updateRule = updateRule;
            this.deleteRule = deleteRule;
            this.deferrability = deferrability;
        }

        public String getForeignKeyName() {
            return foreignKeyName;
        }

        public Long getChildTaskId() {
            return childTaskId;
        }

        public Long getParentTaskId() {
            return parentTaskId;
        }

        public String getChildSchema() {
            return childSchema;
        }

        public String getChildTable() {
            return childTable;
        }

        public String getParentSchema() {
            return parentSchema;
        }

        public String getParentTable() {
            return parentTable;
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

    private static final class Tarjan {
        private final Map<Long, Set<Long>> graph;
        private final Map<Long, Integer> indexes = new HashMap<>();
        private final Map<Long, Integer> lowLinks = new HashMap<>();
        private final Deque<Long> stack = new ArrayDeque<>();
        private final Set<Long> onStack = new HashSet<>();
        private final List<List<Long>> components = new ArrayList<>();
        private int nextIndex;

        private Tarjan(Map<Long, Set<Long>> graph) {
            this.graph = graph;
        }

        private void visit(Long node) {
            indexes.put(node, nextIndex);
            lowLinks.put(node, nextIndex);
            nextIndex++;
            stack.push(node);
            onStack.add(node);

            List<Long> children = new ArrayList<>(graph.get(node));
            Collections.sort(children);
            for (Long child : children) {
                if (!indexes.containsKey(child)) {
                    visit(child);
                    lowLinks.put(node, Math.min(lowLinks.get(node), lowLinks.get(child)));
                } else if (onStack.contains(child)) {
                    lowLinks.put(node, Math.min(lowLinks.get(node), indexes.get(child)));
                }
            }

            if (lowLinks.get(node).equals(indexes.get(node))) {
                List<Long> component = new ArrayList<>();
                Long current;
                do {
                    current = stack.pop();
                    onStack.remove(current);
                    component.add(current);
                } while (!node.equals(current));
                Collections.sort(component);
                components.add(component);
            }
        }
    }

    public static final class DependencyPlan {
        private final List<MigrationTask> orderedTasks;
        private final Map<Long, Set<Long>> prerequisites;
        private final List<List<MigrationTask>> cyclicComponents;
        private final List<List<MigrationTask>> deferredCyclicComponents;
        private final Set<String> externalParentTables;
        private final Set<Long> blockedUnselectedParentTaskIds;
        private final Set<Long> partialParentTaskIds;
        private final int physicalRelationCount;
        private final Set<Long> structureRelatedTaskIds;
        private final List<ForeignKeyRelation> foreignKeyRelations;

        private DependencyPlan(List<MigrationTask> orderedTasks,
                               Map<Long, Set<Long>> prerequisites,
                               List<List<MigrationTask>> cyclicComponents,
                               List<List<MigrationTask>> deferredCyclicComponents,
                               Set<String> externalParentTables,
                               Set<Long> blockedUnselectedParentTaskIds,
                               Set<Long> partialParentTaskIds,
                               int physicalRelationCount,
                               Set<Long> structureRelatedTaskIds,
                               List<ForeignKeyRelation> foreignKeyRelations) {
            this.orderedTasks = Collections.unmodifiableList(new ArrayList<>(orderedTasks));
            Map<Long, Set<Long>> prerequisiteCopy = new LinkedHashMap<>();
            for (Map.Entry<Long, Set<Long>> entry : prerequisites.entrySet()) {
                prerequisiteCopy.put(entry.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(entry.getValue())));
            }
            this.prerequisites = Collections.unmodifiableMap(prerequisiteCopy);
            this.cyclicComponents = Collections.unmodifiableList(new ArrayList<>(cyclicComponents));
            this.deferredCyclicComponents = Collections.unmodifiableList(
                    new ArrayList<>(deferredCyclicComponents));
            this.externalParentTables = Collections.unmodifiableSet(new LinkedHashSet<>(externalParentTables));
            this.blockedUnselectedParentTaskIds = Collections.unmodifiableSet(
                    new LinkedHashSet<>(blockedUnselectedParentTaskIds));
            this.partialParentTaskIds = Collections.unmodifiableSet(
                    new LinkedHashSet<>(partialParentTaskIds));
            this.physicalRelationCount = physicalRelationCount;
            this.structureRelatedTaskIds = Collections.unmodifiableSet(
                    new LinkedHashSet<>(structureRelatedTaskIds));
            this.foreignKeyRelations = Collections.unmodifiableList(
                    new ArrayList<>(foreignKeyRelations));
        }

        private static DependencyPlan empty() {
            return new DependencyPlan(Collections.emptyList(), Collections.emptyMap(),
                    Collections.emptyList(), Collections.emptyList(), Collections.emptySet(),
                    Collections.emptySet(), Collections.emptySet(), 0, Collections.emptySet(),
                    Collections.emptyList());
        }

        public List<MigrationTask> getOrderedTasks() {
            return orderedTasks;
        }

        public Set<Long> getPrerequisites(Long taskId) {
            Set<Long> result = prerequisites.get(taskId);
            return result == null ? Collections.emptySet() : result;
        }

        public List<List<MigrationTask>> getCyclicComponents() {
            return cyclicComponents;
        }

        /**
         * Cyclic components that are executed with deferred foreign-key installation.
         * Their intra-component prerequisite edges are already removed from
         * {@link #getPrerequisites(Long)}.
         */
        public List<List<MigrationTask>> getDeferredCyclicComponents() {
            return deferredCyclicComponents;
        }

        public Set<String> getExternalParentTables() {
            return externalParentTables;
        }

        public Set<Long> getBlockedUnselectedParentTaskIds() {
            return blockedUnselectedParentTaskIds;
        }

        public Set<Long> getPartialParentTaskIds() {
            return partialParentTaskIds;
        }

        public int getPhysicalRelationCount() {
            return physicalRelationCount;
        }

        public Set<Long> getStructureRelatedTaskIds() {
            return structureRelatedTaskIds;
        }

        public List<ForeignKeyRelation> getForeignKeyRelations() {
            return foreignKeyRelations;
        }

        public boolean hasInternalDependencies() {
            for (Set<Long> parentIds : prerequisites.values()) {
                if (!parentIds.isEmpty()) {
                    return true;
                }
            }
            return false;
        }
    }
}
