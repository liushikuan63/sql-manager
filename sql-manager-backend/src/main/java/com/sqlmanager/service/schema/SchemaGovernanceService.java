package com.sqlmanager.service.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.dialect.DatabaseDialectFamily;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.IndexMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.audit.OperationEventService;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers.quoteActual;
import static com.sqlmanager.engine.metadata.JdbcMetadataIdentifiers.quoteActualTable;

/**
 * Schema Governance Service (P4-B2):
 * - Cross-datasource / cross-schema Diff with target-dialect incremental DDL generation
 * - Data Dictionary export (JSON / Markdown)
 * - ER Graph extraction (Vue Flow compatible nodes + FK edges)
 */
@Slf4j
@Service
public class SchemaGovernanceService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CONFIRM_TOKEN_TTL_MS = 10L * 60L * 1000L;

    private final DataSourceMapper dataSourceMapper;
    private final JdbcConnectionFactory connectionFactory;
    private final MetadataExtractorFactory metadataExtractorFactory;
    private final DDLGeneratorFactory ddlGeneratorFactory;
    private volatile JdbcTemplate jdbcTemplate;
    private volatile OperationEventService operationEventService;
    private final Map<String, PendingDdlToken> pendingTokens = new ConcurrentHashMap<>();

    private static final class PendingDdlToken {
        final Long datasourceId;
        final String schemaName;
        final String statementsHash;
        final long expiresAtMs;

        PendingDdlToken(Long datasourceId, String schemaName, String statementsHash, long expiresAtMs) {
            this.datasourceId = datasourceId;
            this.schemaName = schemaName;
            this.statementsHash = statementsHash;
            this.expiresAtMs = expiresAtMs;
        }
    }

    @Autowired
    public SchemaGovernanceService(DataSourceMapper dataSourceMapper,
                                   JdbcConnectionFactory connectionFactory,
                                   MetadataExtractorFactory metadataExtractorFactory,
                                   DDLGeneratorFactory ddlGeneratorFactory) {
        this.dataSourceMapper = dataSourceMapper;
        this.connectionFactory = connectionFactory;
        this.metadataExtractorFactory = metadataExtractorFactory;
        this.ddlGeneratorFactory = ddlGeneratorFactory;
    }

    @Autowired(required = false)
    public void setJdbcTemplate(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Autowired(required = false)
    public void setOperationEventService(OperationEventService operationEventService) {
        this.operationEventService = operationEventService;
    }

    @Data
    public static class SchemaDiffRequest {
        private Long sourceDatasourceId;
        private String sourceSchema;
        private Long targetDatasourceId;
        private String targetSchema;
    }

    public static final class ForeignKeyEdge {
        public final String fkName;
        public final String fromTable;
        public final String fromColumn;
        public final String toTable;
        public final String toColumn;

        public ForeignKeyEdge(String fkName, String fromTable, String fromColumn, String toTable, String toColumn) {
            this.fkName = fkName;
            this.fromTable = fromTable;
            this.fromColumn = fromColumn;
            this.toTable = toTable;
            this.toColumn = toColumn;
        }
    }

    public Map<String, Object> diffSchemas(SchemaDiffRequest req) throws Exception {
        if (req == null || req.getSourceDatasourceId() == null || req.getTargetDatasourceId() == null) {
            throw new IllegalArgumentException("sourceDatasourceId and targetDatasourceId are required");
        }
        DataSource srcDs = requireDataSource(req.getSourceDatasourceId());
        DataSource dstDs = requireDataSource(req.getTargetDatasourceId());

        List<TableMeta> srcTables;
        String sourceSchema;
        try (Connection source = connectionFactory.getConnection(srcDs)) {
            sourceSchema = effectiveNamespace(source, srcDs, req.getSourceSchema());
            srcTables = loadFullTables(source, srcDs, sourceSchema);
        }
        DDLGenerator generator = safeGenerator(dstDs.getDbType());
        Map<String, Object> diff;
        String targetSchema;
        try (Connection target = connectionFactory.getConnection(dstDs)) {
            targetSchema = effectiveNamespace(target, dstDs, req.getTargetSchema());
            List<TableMeta> dstTables = loadFullTables(target, dstDs, targetSchema);
            diff = computeSchemaDiff(srcTables, dstTables, dstDs.getDbType(), generator, target,
                    isPostgres(srcDs.getDbType()), targetSchema);
        }
        diff.put("sourceDatasourceName", srcDs.getName());
        diff.put("targetDatasourceName", dstDs.getName());
        diff.put("sourceSchema", sourceSchema);
        diff.put("targetSchema", targetSchema);
        return diff;
    }

    /**
     * Pure deterministic schema diff & incremental DDL generator.
     */
    public Map<String, Object> computeSchemaDiff(List<TableMeta> srcTables, List<TableMeta> dstTables,
                                                 String targetDbType, DDLGenerator generator) {
        return computeSchemaDiff(srcTables, dstTables, targetDbType, generator, null, isPostgres(targetDbType), null);
    }

    private Map<String, Object> computeSchemaDiff(List<TableMeta> srcTables, List<TableMeta> dstTables,
                                                   String targetDbType, DDLGenerator generator, Connection target,
                                                   boolean postgresSource, String targetSchema) {
        boolean blocked = false;
        boolean isPg = isPostgres(targetDbType);
        Map<String, TableMeta> srcMap = indexTables(srcTables, isPg);
        Map<String, TableMeta> dstMap = indexTables(dstTables, isPg);

        List<Map<String, Object>> tableDiffs = new ArrayList<>();
        List<String> ddlStatements = new ArrayList<>();
        int addedCount = 0;
        int droppedCount = 0;
        int modifiedCount = 0;

        for (Map.Entry<String, TableMeta> entry : srcMap.entrySet()) {
            String key = entry.getKey();
            TableMeta src = entry.getValue();
            TableMeta dst = dstMap.get(key);
            if (dst == null) {
                addedCount++;
                String createDdl = createTargetTable(src, targetSchema, generator);
                ddlStatements.add(createDdl);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tableName", src.getTableName());
                item.put("changeType", "ADDED");
                item.put("columnChanges", Collections.emptyList());
                item.put("ddl", Collections.singletonList(createDdl));
                tableDiffs.add(item);
            } else {
                List<Map<String, Object>> colChanges = new ArrayList<>();
                List<String> alterDdls = new ArrayList<>();
                blocked |= diffColumns(src, dst, isPg, isPg && postgresSource, generator, colChanges, alterDdls, target);
                if (!colChanges.isEmpty()) {
                    modifiedCount++;
                    ddlStatements.addAll(alterDdls);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("tableName", src.getTableName());
                    item.put("changeType", "MODIFIED");
                    item.put("columnChanges", colChanges);
                    item.put("ddl", alterDdls);
                    tableDiffs.add(item);
                }
            }
        }

        for (Map.Entry<String, TableMeta> entry : dstMap.entrySet()) {
            if (!srcMap.containsKey(entry.getKey())) {
                droppedCount++;
                TableMeta dst = entry.getValue();
                String dropComment = "-- REVIEW BEFORE EXECUTE: DROP TABLE " + quote(generator, dst.getTableName()) + ";";
                ddlStatements.add(dropComment);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tableName", dst.getTableName());
                item.put("changeType", "DROPPED");
                item.put("columnChanges", Collections.emptyList());
                item.put("ddl", Collections.singletonList(dropComment));
                tableDiffs.add(item);
            }
        }

        // 不下发残缺的批次，也不让单表预览成为绕开阻断的执行清单。
        if (blocked) {
            ddlStatements.clear();
            for (Map<String, Object> table : tableDiffs) table.put("ddl", Collections.emptyList());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("blocked", blocked);
        result.put("targetDbType", targetDbType);
        result.put("addedTableCount", addedCount);
        result.put("droppedTableCount", droppedCount);
        result.put("modifiedTableCount", modifiedCount);
        result.put("tables", tableDiffs);
        // Keep review suggestions in the preview only. The UI sends ddlStatements to apply.
        result.put("combinedDdl", String.join("\n\n", ddlStatements));
        int previewCount = ddlStatements.size();
        ddlStatements.removeIf(sql -> sql.startsWith("-- REVIEW BEFORE EXECUTE:") || !hasSqlToken(sql));
        result.put("reviewOnlyCount", previewCount - ddlStatements.size());
        result.put("ddlStatements", ddlStatements);
        return result;
    }

    public Map<String, Object> generateDictionary(Long datasourceId, String schemaName, String format) throws Exception {
        DataSource ds = requireDataSource(datasourceId);
        List<TableMeta> tables;
        try (Connection conn = connectionFactory.getConnection(ds)) {
            schemaName = effectiveNamespace(conn, ds, schemaName);
            tables = loadFullTables(conn, ds, schemaName);
        }
        String fmt = format == null ? "JSON" : format.trim().toUpperCase(Locale.ROOT);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasourceId", ds.getId());
        out.put("datasourceName", ds.getName());
        out.put("dbType", ds.getDbType());
        out.put("schemaName", schemaName);
        out.put("tableCount", tables.size());
        out.put("format", fmt);
        if ("MARKDOWN".equals(fmt)) {
            out.put("markdown", renderMarkdownDictionary(ds.getName(), schemaName, tables));
        } else {
            out.put("tables", tables);
        }
        return out;
    }

    public static String renderMarkdownDictionary(String dsName, String schemaName, List<TableMeta> tables) {
        StringBuilder md = new StringBuilder();
        md.append("# Data Dictionary: ").append(dsName == null ? "Database" : dsName);
        if (schemaName != null && !schemaName.trim().isEmpty()) {
            md.append(" (`").append(schemaName).append("`)");
        }
        md.append("\n\n");
        md.append("Total tables: **").append(tables.size()).append("**\n\n");
        for (TableMeta t : tables) {
            md.append("## ").append(t.getTableName()).append("\n");
            if (t.getComment() != null && !t.getComment().trim().isEmpty()) {
                md.append("> ").append(t.getComment().trim()).append("\n\n");
            }
            md.append("| Column | Type | Nullable | PK | Default | Comment |\n");
            md.append("| --- | --- | --- | --- | --- | --- |\n");
            if (t.getColumns() != null) {
                for (ColumnMeta c : t.getColumns()) {
                    md.append("| `").append(c.getColumnName()).append("` | ")
                            .append(formatColType(c)).append(" | ")
                            .append(c.isNullable() ? "YES" : "NO").append(" | ")
                            .append(c.isPrimaryKey() ? "PK" : "").append(" | ")
                            .append(c.getDefaultValue() == null ? "" : c.getDefaultValue()).append(" | ")
                            .append(c.getComment() == null ? "" : c.getComment().replace("|", "\\|"))
                            .append(" |\n");
                }
            }
            if (t.getIndexes() != null && !t.getIndexes().isEmpty()) {
                md.append("\n**Indexes:** ");
                List<String> idxLabels = new ArrayList<>();
                for (IndexMeta idx : t.getIndexes()) {
                    idxLabels.add("`" + idx.getIndexName() + "` ("
                            + (idx.isUnique() ? "UNIQUE " : "")
                            + (idx.getColumnNames() == null ? "" : String.join(", ", idx.getColumnNames()))
                            + ")");
                }
                md.append(String.join("; ", idxLabels)).append("\n");
            }
            md.append("\n");
        }
        return md.toString();
    }

    public Map<String, Object> extractErGraph(Long datasourceId, String schemaName) throws Exception {
        DataSource ds = requireDataSource(datasourceId);
        List<TableMeta> tables;
        List<ForeignKeyEdge> fks = new ArrayList<>();
        int omitted = 0;
        try (Connection conn = connectionFactory.getConnection(ds)) {
            schemaName = effectiveNamespace(conn, ds, schemaName);
            tables = loadFullTables(conn, ds, schemaName);
            DatabaseMetaData meta = conn.getMetaData();
            boolean useCatalog = usesCatalog(ds);
            String catalog = useCatalog ? schemaName : conn.getCatalog();
            String schema = useCatalog ? null : schemaName;
            Set<String> localTables = new HashSet<>();
            for (TableMeta t : tables) localTables.add(t.getTableName());
            for (TableMeta t : tables) {
                try (ResultSet rs = meta.getImportedKeys(catalog, schema, t.getTableName())) {
                    while (rs.next()) {
                        // ER nodes are keyed by table name within this one schema. A foreign
                        // parent with the same table name must never resolve to a local node.
                        String fkName = rs.getString("FK_NAME");
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String pkTable = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        if (!localTables.contains(pkTable) || fkCol == null || pkCol == null
                                || !t.getTableName().equals(rs.getString("FKTABLE_NAME"))
                                || !matchesNamespace(catalog, schema, rs.getString("PKTABLE_CAT"), rs.getString("PKTABLE_SCHEM"))
                                || !matchesNamespace(catalog, schema, rs.getString("FKTABLE_CAT"), rs.getString("FKTABLE_SCHEM"))) {
                            omitted++;
                            continue;
                        }
                        fks.add(new ForeignKeyEdge(
                                fkName == null ? t.getTableName() + "_" + fkCol : fkName,
                                t.getTableName(), fkCol, pkTable, pkCol));
                    }
                } catch (Exception ignored) {
                    // Some drivers/tables do not expose imported keys
                }
            }
        }
        Map<String, Object> graph = buildErGraph(tables, fks);
        graph.put("omittedRelationCount", omitted);
        graph.put("datasourceId", ds.getId());
        graph.put("datasourceName", ds.getName());
        graph.put("schemaName", schemaName);
        return graph;
    }

    public static Map<String, Object> buildErGraph(List<TableMeta> tables, List<ForeignKeyEdge> fks) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        int colsPerRow = 4;
        for (int i = 0; i < tables.size(); i++) {
            TableMeta t = tables.get(i);
            Map<String, Object> pos = new LinkedHashMap<>();
            pos.put("x", (i % colsPerRow) * 320);
            pos.put("y", (i / colsPerRow) * 260);

            List<Map<String, Object>> cols = new ArrayList<>();
            if (t.getColumns() != null) {
                for (ColumnMeta c : t.getColumns()) {
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("name", c.getColumnName());
                    cm.put("type", formatColType(c));
                    cm.put("primaryKey", c.isPrimaryKey());
                    cm.put("nullable", c.isNullable());
                    cols.add(cm);
                }
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tableName", t.getTableName());
            data.put("comment", t.getComment());
            data.put("columns", cols);

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", t.getTableName());
            node.put("type", "erTable");
            node.put("position", pos);
            node.put("data", data);
            nodes.add(node);
        }

        List<Map<String, Object>> edges = new ArrayList<>();
        int idx = 0;
        for (ForeignKeyEdge fk : fks) {
            Map<String, Object> edge = new LinkedHashMap<>();
            edge.put("id", "fk_" + (++idx) + "_" + fk.fkName);
            edge.put("source", fk.fromTable);
            edge.put("target", fk.toTable);
            edge.put("label", fk.fromColumn + " -> " + fk.toColumn);
            edge.put("animated", false);
            edges.add(edge);
        }

        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("tableCount", tables.size());
        graph.put("relationCount", edges.size());
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        return graph;
    }

    private boolean diffColumns(TableMeta src, TableMeta dst, boolean isPg, boolean pgTemporal, DDLGenerator generator,
                                List<Map<String, Object>> colChanges, List<String> alterDdls, Connection target) {
        Map<String, ColumnMeta> srcCols = indexColumns(src.getColumns(), isPg);
        Map<String, ColumnMeta> dstCols = indexColumns(dst.getColumns(), isPg);
        String qTable = isPg ? quoteActualTable(dst.getSchemaName(), dst.getTableName(), "POSTGRESQL")
                : quote(generator, src.getTableName());
        Map<String, Map<String, Object>> toValidate = new LinkedHashMap<>();

        for (Map.Entry<String, ColumnMeta> e : srcCols.entrySet()) {
            ColumnMeta sc = e.getValue();
            ColumnMeta dc = dstCols.get(e.getKey());
            String sType = diffColumnType(sc, pgTemporal);
            if (dc == null) {
                Map<String, Object> ch = new LinkedHashMap<>();
                ch.put("columnName", sc.getColumnName());
                ch.put("changeType", "ADDED");
                ch.put("afterType", sType);
                colChanges.add(ch);
                String name = isPg ? quoteActual(sc.getColumnName(), "POSTGRESQL") : quote(generator, sc.getColumnName());
                alterDdls.add("ALTER TABLE " + qTable + " ADD COLUMN " + name
                        + " " + sType + (sc.isNullable() ? "" : " NOT NULL") + ";");
            } else {
                String dType = diffColumnType(dc, pgTemporal);
                boolean typeChanged = !sType.equalsIgnoreCase(dType);
                boolean nullabilityChanged = sc.isNullable() != dc.isNullable();
                if (typeChanged || nullabilityChanged) {
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("columnName", sc.getColumnName());
                    ch.put("changeType", "MODIFIED");
                    ch.put("beforeType", dType + (dc.isNullable() ? " NULL" : " NOT NULL"));
                    ch.put("afterType", sType + (sc.isNullable() ? " NULL" : " NOT NULL"));
                    colChanges.add(ch);
                    if (isPg) {
                        String alter = "ALTER COLUMN " + quoteActual(dc.getColumnName(), "POSTGRESQL");
                        List<String> actions = new ArrayList<>();
                        ch.put("lockMode", "ACCESS EXCLUSIVE");
                        ch.put("columnName", dc.getColumnName());
                        if (typeChanged) actions.add(alter + " TYPE " + sType);
                        if (nullabilityChanged) {
                            String action = sc.isNullable() ? "DROP NOT NULL" : "SET NOT NULL";
                            ch.put("nullabilityAction", action);
                            actions.add(alter + " " + action);
                            if (!sc.isNullable()) toValidate.put(dc.getColumnName(), ch);
                        }
                        // 同一列的两种动作分开生成、单语句提交；预检后若出现 NULL，由 PG 原子拒绝。
                        alterDdls.add("ALTER TABLE " + qTable + " " + String.join(", ", actions) + ";");
                    } else {
                        alterDdls.add("ALTER TABLE " + qTable + " MODIFY COLUMN " + quote(generator, sc.getColumnName())
                                + " " + sType + (sc.isNullable() ? " NULL" : " NOT NULL") + ";");
                    }
                }
            }
        }
        for (Map.Entry<String, ColumnMeta> e : dstCols.entrySet()) {
            if (!srcCols.containsKey(e.getKey())) {
                ColumnMeta dc = e.getValue();
                Map<String, Object> ch = new LinkedHashMap<>();
                ch.put("columnName", dc.getColumnName());
                ch.put("changeType", "DROPPED");
                ch.put("beforeType", diffColumnType(dc, pgTemporal));
                colChanges.add(ch);
                alterDdls.add("-- REVIEW BEFORE EXECUTE: ALTER TABLE " + qTable
                        + " DROP COLUMN " + quote(generator, dc.getColumnName()) + ";");
            }
        }
        return target != null && !toValidate.isEmpty() && hasNullBlockers(target, qTable, toValidate);
    }

    /** 每张表只扫描一次；数量仅用于预览，执行仍由 SET NOT NULL 校验，不推断默认值或回填。 */
    private static boolean hasNullBlockers(Connection target, String table, Map<String, Map<String, Object>> columns) {
        List<String> counts = new ArrayList<>();
        for (String name : columns.keySet()) counts.add("COUNT(*) - COUNT(" + quoteActual(name, "POSTGRESQL") + ")");
        try (Statement stmt = target.createStatement()) {
            stmt.setQueryTimeout(60);
            try (ResultSet rs = stmt.executeQuery("SELECT " + String.join(", ", counts) + " FROM " + table)) {
                if (!rs.next()) throw new SQLException("NULL_COUNT_UNAVAILABLE");
                int i = 0;
                boolean blocked = false;
                for (Map<String, Object> change : columns.values()) {
                    long count = rs.getLong(++i);
                    if (rs.wasNull()) throw new SQLException("NULL_COUNT_UNAVAILABLE");
                    change.put("nullCount", count);
                    if (count > 0) {
                        change.put("blockedReason", "NULL_BACKFILL_REQUIRED");
                        blocked = true;
                    }
                }
                return blocked;
            }
        } catch (SQLException unavailable) {
            for (Map<String, Object> change : columns.values()) {
                change.remove("nullCount");
                change.put("blockedReason", "NULL_COUNT_UNAVAILABLE");
            }
            return true;
        }
    }

    private static boolean matchesNamespace(String catalog, String schema, String reportedCatalog, String reportedSchema) {
        if (schema == null) {
            // MySQL drivers can report a database as a catalog or as a schema.
            String database = reportedCatalog == null || reportedCatalog.isEmpty() ? reportedSchema : reportedCatalog;
            return catalog != null && catalog.equals(database);
        }
        return schema.equals(reportedSchema) && (catalog == null || reportedCatalog == null
                || reportedCatalog.isEmpty() || catalog.equals(reportedCatalog));
    }

    private static boolean usesCatalog(DataSource ds) {
        return DatabaseProductRegistry.familyOf(ds.getDbType()) == DatabaseDialectFamily.MYSQL
                || "MARIADB".equalsIgnoreCase(ds.getDbType());
    }

    /** PostgreSQL 的库名不是默认 schema。让采集、预览与应用都使用同一物理命名空间。 */
    private static String effectiveNamespace(Connection conn, DataSource ds, String requested) throws SQLException {
        if (requested != null && !requested.trim().isEmpty()) return requested.trim();
        String name;
        if (usesCatalog(ds)) name = conn.getCatalog();
        else if (isPostgres(ds.getDbType())) name = conn.getSchema();
        else return ds.getDbName();
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("DDL_NAMESPACE_UNAVAILABLE");
        return name;
    }

    private static void selectDdlNamespace(Connection conn, DataSource ds, String name) {
        if (name.isEmpty()) return;
        boolean catalog = usesCatalog(ds);
        try {
            if (catalog) conn.setCatalog(name);
            else conn.setSchema(name);
            // 部分驱动忽略切换请求。执行前回读，防止在连接默认库上执行未限定名的 DDL。
            if (name.equals(catalog ? conn.getCatalog() : conn.getSchema())) return;
        } catch (SQLException | UnsupportedOperationException | AbstractMethodError ignored) {
            // 与静默忽略选择使用同一错误码，不回传驱动内部信息。
        }
        throw new IllegalArgumentException("DDL_NAMESPACE_UNAVAILABLE");
    }

    private List<TableMeta> loadFullTables(Connection conn, DataSource ds, String effectiveSchema) throws Exception {
        MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
        List<TableMeta> result = new ArrayList<>();
        List<TableMeta> summaries = extractor.extractTables(conn, effectiveSchema);
        for (TableMeta t : summaries) {
            TableMeta full = extractor.extractFullTable(conn, effectiveSchema, t.getTableName());
            if (full != null) result.add(full);
        }
        return result;
    }

    /**
     * R8-B11: Controlled DDL dry-run inspection that also issues a single-use confirm token
     * bound to (datasourceId, schemaName, statementsHash).
     */
    public Map<String, Object> dryRunDdl(Long datasourceId, String schemaName, List<String> statements) {
        if (statements == null || statements.isEmpty()) {
            throw new IllegalArgumentException("statements is required");
        }
        String normalizedSchema = schemaName == null ? "" : schemaName.trim();
        Map<String, Object> map = inspectDdlStatements(statements);
        // 只在风险匹配时查询方言，保留离线预检；未知数据源按可能为 PG 处理。
        if (Boolean.TRUE.equals(map.get("temporalPrecisionReview")) && datasourceId != null && dataSourceMapper != null) {
            DataSource target = dataSourceMapper.selectById(datasourceId);
            if (target != null && target.getDbType() != null && !isPostgres(target.getDbType())) {
                map = inspectDdlStatements(statements, false);
            }
        }
        String statementsHash = sha256Hex(String.valueOf(datasourceId) + "|" + normalizedSchema + "|"
                + String.join("\n;\n", statements));
        String confirmToken = UUID.randomUUID().toString();
        pruneExpiredTokens();
        if (datasourceId != null) {
            pendingTokens.put(confirmToken, new PendingDdlToken(
                    datasourceId, normalizedSchema, statementsHash, System.currentTimeMillis() + CONFIRM_TOKEN_TTL_MS));
        }
        map.put("datasourceId", datasourceId);
        map.put("schemaName", normalizedSchema);
        map.put("statementsHash", statementsHash);
        map.put("confirmToken", confirmToken);
        return map;
    }

    /**
     * R8-B11: Real controlled DDL execution against target datasource with pre-execution
     * t_schema_baseline snapshot persistence, single-use confirm token validation for destructive DDL,
     * and tamper-evident audit logging.
     */
    public Map<String, Object> applyDdl(Long datasourceId, String schemaName, List<String> statements,
                                        boolean confirmDestructive, String confirmToken, Long operatorId) throws Exception {
        if (datasourceId == null) {
            throw new IllegalArgumentException("datasourceId is required");
        }
        if (statements == null || statements.isEmpty()) {
            throw new IllegalArgumentException("statements is required");
        }
        String normalizedSchema = schemaName == null ? "" : schemaName.trim();
        DataSource targetDs = requireDataSource(datasourceId);
        Map<String, Object> inspection = inspectDdlStatements(statements, isPostgres(targetDs.getDbType()));
        // Validate the entire batch before consuming a token, persisting a baseline or running any SQL.
        if (Boolean.TRUE.equals(inspection.get("reviewRequired"))) {
            throw new IllegalArgumentException("DDL_REVIEW_REQUIRED");
        }
        boolean destructive = Boolean.TRUE.equals(inspection.get("destructive"));
        if (destructive && !confirmDestructive) {
            throw new IllegalArgumentException("DESTRUCTIVE_DDL_CONFIRM_REQUIRED");
        }

        String statementsHash = sha256Hex(datasourceId + "|" + normalizedSchema + "|"
                + String.join("\n;\n", statements));
        if (destructive) {
            if (confirmToken == null || confirmToken.trim().isEmpty()) {
                throw new IllegalArgumentException("DDL_CONFIRM_TOKEN_REQUIRED");
            }
            PendingDdlToken token = pendingTokens.remove(confirmToken.trim());
            if (token == null
                    || System.currentTimeMillis() > token.expiresAtMs
                    || !Objects.equals(token.datasourceId, datasourceId)
                    || !Objects.equals(token.schemaName, normalizedSchema)
                    || !Objects.equals(token.statementsHash, statementsHash)) {
                throw new IllegalArgumentException("DDL_CONFIRM_TOKEN_INVALID");
            }
        } else if (confirmToken != null && !confirmToken.trim().isEmpty()) {
            pendingTokens.remove(confirmToken.trim());
        }

        String baselineId = UUID.randomUUID().toString();
        int executedCount = 0;
        List<String> executedStatements = new ArrayList<>();
        try (Connection conn = connectionFactory.getConnection(targetDs)) {
            selectDdlNamespace(conn, targetDs, normalizedSchema);
            // 先核对目标，再用同一连接取基线与执行，避免把切换失败的 SQL 归入目标库历史。
            String namespace = effectiveNamespace(conn, targetDs, normalizedSchema);
            List<TableMeta> preSnapshot = metadataExtractorFactory == null ? Collections.emptyList()
                    : loadFullTables(conn, targetDs, namespace);
            persistBaseline(baselineId, datasourceId, namespace == null ? "" : namespace,
                    JSON.writeValueAsString(preSnapshot), String.join(";\n", statements),
                    operatorId == null ? 0L : operatorId);
            for (int i = 0; i < statements.size(); i++) {
                String sql = statements.get(i);
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(60);
                    stmt.execute(sql);
                    executedCount++;
                    executedStatements.add(sql);
                } catch (Exception ex) {
                    String reason = ex instanceof SQLException && "23502".equals(((SQLException) ex).getSQLState())
                            ? "NULL_BACKFILL_REQUIRED" : "DDL_EXECUTION_FAILED";
                    recordDdlAudit(operatorId, datasourceId, normalizedSchema, baselineId,
                            executedCount, statements.size(), destructive, "FAILED: " + reason);
                    throw new IllegalStateException(reason + " at statement #" + (i + 1), ex);
                }
            }
        }

        recordDdlAudit(operatorId, datasourceId, normalizedSchema, baselineId,
                executedCount, statements.size(), destructive, "SUCCESS");

        Map<String, Object> result = new LinkedHashMap<>(inspection);
        result.put("baselineId", baselineId);
        result.put("datasourceId", datasourceId);
        result.put("schemaName", normalizedSchema);
        result.put("statementsHash", statementsHash);
        result.put("applied", true);
        result.put("executedCount", executedCount);
        result.put("executedStatements", executedStatements);
        result.put("confirmedDestructive", confirmDestructive);
        return result;
    }

    public List<Map<String, Object>> listBaselines(Long datasourceId, String schemaName) {
        return listBaselines(datasourceId, schemaName, null, null);
    }

    public List<Map<String, Object>> listBaselines(Long datasourceId, String schemaName, Long actorId, String globalRole) {
        if (jdbcTemplate == null) return Collections.emptyList();
        if (datasourceId == null) throw new IllegalArgumentException("datasourceId is required for schema baseline history");
        requireDataSource(datasourceId);
        StringBuilder sql = new StringBuilder(
                "SELECT id, datasource_id, schema_name, ddl_executed, operator_id, created_at, snapshot_json "
                        + "FROM t_schema_baseline WHERE datasource_id=?");
        List<Object> params = new ArrayList<>();
        params.add(datasourceId);
        if (schemaName != null && !schemaName.trim().isEmpty()) {
            sql.append(" AND schema_name = ?");
            params.add(schemaName.trim());
        }
        sql.append(" ORDER BY created_at DESC");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Object rawDatasource = row.get("datasource_id") != null ? row.get("datasource_id") : row.get("DATASOURCE_ID");
            Long rowDatasource = rawDatasource instanceof Number ? ((Number) rawDatasource).longValue() : datasourceId;
            if (actorId != null && !com.sqlmanager.service.ProjectAccessService.ADMIN.equals(globalRole)) {
                List<Long> projects = jdbcTemplate.queryForList(
                        "SELECT id FROM t_migration_project WHERE deleted=0 AND (src_source_id=? OR dest_source_id=?)",
                        Long.class, rowDatasource, rowDatasource);
                if (projects.isEmpty()) throw com.sqlmanager.common.security.ProjectAccessException.notFound();
                boolean readable = false;
                com.sqlmanager.service.ProjectAccessService access = new com.sqlmanager.service.ProjectAccessService(jdbcTemplate);
                for (Long project : projects) {
                    try { access.requireRead(project, actorId, globalRole); readable = true; break; }
                    catch (com.sqlmanager.common.security.ProjectAccessException denied) { }
                }
                if (!readable) throw com.sqlmanager.common.security.ProjectAccessException.notFound();
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id") != null ? row.get("id") : row.get("ID"));
            item.put("datasourceId", rawDatasource);
            item.put("schemaName", row.get("schema_name") != null ? row.get("schema_name") : row.get("SCHEMA_NAME"));
            item.put("ddlExecuted", row.get("ddl_executed") != null ? row.get("ddl_executed") : row.get("DDL_EXECUTED"));
            item.put("operatorId", row.get("operator_id") != null ? row.get("operator_id") : row.get("OPERATOR_ID"));
            item.put("createdAt", row.get("created_at") != null ? row.get("created_at") : row.get("CREATED_AT"));
            item.put("snapshotJson", row.get("snapshot_json") != null ? row.get("snapshot_json") : row.get("SNAPSHOT_JSON"));
            out.add(item);
        }
        return out;
    }

    private static final java.util.regex.Pattern DESTRUCTIVE_DDL_PATTERN = java.util.regex.Pattern.compile(
            "\\b(DROP\\s+(TABLE|DATABASE|SCHEMA|VIEW|INDEX|COLUMN)|TRUNCATE\\s+(TABLE\\s+)?\\S+|ALTER\\s+TABLE\\s+\\S+\\s+DROP\\b|DELETE\\s+FROM\\b)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    // 预检和执行收到的是 DDL 而非原始列元数据。无法推断原精度，目标小于 6 时一律先核对舍入风险。
    private static final Pattern PG_TEMPORAL_REVIEW = Pattern.compile(
            "\\bTYPE\\s+(?:PG_CATALOG\\s*\\.\\s*)?TIME(?:STAMP)?(?:TZ)?\\s*\\(\\s*0*[0-5]\\s*\\)");

    public static Map<String, Object> inspectDdlStatements(List<String> statements) {
        return inspectDdlStatements(statements, true);
    }

    // Stop at the first SQL token. Comments and semicolons alone cannot execute DDL.
    private static boolean hasSqlToken(String sql) {
        if (sql == null) return false;
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (sql.startsWith("/*", i)) {
                depth++;
                i++;
            } else if (depth > 0) {
                if (sql.startsWith("*/", i)) {
                    depth--;
                    i++;
                }
            } else if (sql.startsWith("--", i) || ch == '#') {
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
            } else if (!Character.isWhitespace(ch) && ch != ';') {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> inspectDdlStatements(List<String> statements, boolean postgres) {
        List<String> warnings = new ArrayList<>();
        boolean temporalReview = false;
        boolean otherDestructive = false;
        boolean reviewRequired = false;
        for (String sql : statements) {
            if (!hasSqlToken(sql)) reviewRequired = true;
            String normalized = sql == null ? "" : sql.replaceAll("\\s+", " ").trim();
            String upper = normalized.toUpperCase(Locale.ROOT);
            if (upper.contains("ALTER COLUMN ") && upper.contains("SET NOT NULL")) {
                warnings.add("SET NOT NULL: ACCESS EXCLUSIVE; validate existing NULLs; separate backfill required if present");
            } else if (upper.contains("ALTER COLUMN ") && upper.contains("DROP NOT NULL")) {
                warnings.add("DROP NOT NULL: ACCESS EXCLUSIVE; allows future NULLs");
            }
            if (postgres && upper.contains("ALTER ") && PG_TEMPORAL_REVIEW.matcher(upper).find()) {
                temporalReview = true;
                warnings.add("PG_TEMPORAL_PRECISION_REVIEW: reducing fractional seconds can round existing values; "
                        + "increasing precision later cannot restore them");
            }
            if (DESTRUCTIVE_DDL_PATTERN.matcher(normalized).find()) {
                otherDestructive = true;
                warnings.add("DESTRUCTIVE_DDL: " + sql);
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("statementCount", statements.size());
        if (reviewRequired) {
            map.put("reviewRequired", true);
            warnings.add("DDL_REVIEW_REQUIRED");
        }
        map.put("destructive", temporalReview || otherDestructive);
        if (temporalReview) {
            map.put("temporalPrecisionReview", true);
            if (otherDestructive) map.put("otherDestructive", true);
        }
        map.put("warnings", warnings);
        map.put("statements", statements);
        return map;
    }

    private void persistBaseline(String baselineId, Long datasourceId, String schemaName,
                                 String snapshotJson, String ddlExecuted, long operatorId) {
        if (jdbcTemplate == null) {
            return;
        }
        jdbcTemplate.update(
                "INSERT INTO t_schema_baseline (id, datasource_id, schema_name, snapshot_json, ddl_executed, operator_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                baselineId, datasourceId, schemaName, snapshotJson, ddlExecuted, operatorId, Timestamp.from(Instant.now()));
    }

    private void recordDdlAudit(Long operatorId, Long datasourceId, String schemaName, String baselineId,
                                int executedCount, int totalCount, boolean destructive, String status) {
        if (operationEventService == null) {
            return;
        }
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("datasourceId", datasourceId);
            detail.put("schemaName", schemaName);
            detail.put("baselineId", baselineId);
            detail.put("executedCount", executedCount);
            detail.put("totalCount", totalCount);
            detail.put("destructive", destructive);
            detail.put("status", status);
            operationEventService.appendDenied(
                    operatorId == null ? 0L : operatorId,
                    "SCHEMA_DDL_APPLY",
                    "DATASOURCE",
                    String.valueOf(datasourceId),
                    detail);
        } catch (Exception ex) {
            log.warn("Failed to record SCHEMA_DDL_APPLY audit event: {}", ex.getMessage());
        }
    }

    private void pruneExpiredTokens() {
        long now = System.currentTimeMillis();
        pendingTokens.entrySet().removeIf(e -> e.getValue().expiresAtMs < now);
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private DataSource requireDataSource(Long id) {
        DataSource ds = dataSourceMapper.selectById(id);
        if (ds == null) {
            throw new IllegalArgumentException("DataSource not found: " + id);
        }
        return ds;
    }

    private DDLGenerator safeGenerator(String dbType) {
        try {
            return ddlGeneratorFactory == null ? null : ddlGeneratorFactory.getGenerator(dbType);
        } catch (Exception ignored) {
            return null;
        }
    }

    // PG 的 JDBC 元数据已是物理名称；再次折叠会让 "Qty" 和 qty 互相覆盖。
    private static String identifierKey(String name, boolean isPg) {
        return isPg ? name : name.toLowerCase(Locale.ROOT);
    }

    private static Map<String, TableMeta> indexTables(List<TableMeta> tables, boolean isPg) {
        Map<String, TableMeta> map = new LinkedHashMap<>();
        if (tables != null) {
            for (TableMeta t : tables) {
                if (t != null && t.getTableName() != null) {
                    map.put(identifierKey(t.getTableName(), isPg), t);
                }
            }
        }
        return map;
    }

    private static Map<String, ColumnMeta> indexColumns(List<ColumnMeta> cols, boolean isPg) {
        Map<String, ColumnMeta> map = new LinkedHashMap<>();
        if (cols != null) {
            for (ColumnMeta c : cols) {
                if (c != null && c.getColumnName() != null) {
                    map.put(identifierKey(c.getColumnName(), isPg), c);
                }
            }
        }
        return map;
    }

    private static String quote(DDLGenerator generator, String ident) {
        return generator != null ? generator.quoteIdentifier(ident) : "\"" + ident + "\"";
    }

    private static boolean isPostgres(String dbType) {
        return dbType != null && dbType.toUpperCase(Locale.ROOT).contains("POSTGRES");
    }

    private static final Pattern PG_TEMPORAL_TYPE = Pattern.compile(
            "(time(?:stamp)?)(tz)?(?:\\s*\\(\\s*([0-6])\\s*\\))?(?:\\s+(with|without)\\s+time\\s+zone)?",
            Pattern.CASE_INSENSITIVE);

    /** PG 的默认时间精度为 6；0 是有效声明，不能当作缺失。时区修饰符放在精度之后。 */
    private static String diffColumnType(ColumnMeta column, boolean pgTemporal) {
        if (pgTemporal && column.getOriginalTypeName() != null) {
            Matcher type = PG_TEMPORAL_TYPE.matcher(column.getOriginalTypeName().trim());
            if (type.matches()) {
                Integer scale = type.group(3) == null ? column.getScale() : Integer.valueOf(type.group(3));
                int digits = scale == null ? 6 : scale;
                if (digits < 0 || digits > 6) throw new IllegalArgumentException("PG_TEMPORAL_PRECISION_OUT_OF_RANGE");
                boolean zoned = type.group(2) != null || "with".equalsIgnoreCase(type.group(4));
                return type.group(1).toLowerCase(Locale.ROOT) + "(" + digits + ")" + (zoned ? " with time zone" : "");
            }
        }
        return formatColType(column);
    }

    private static String formatColType(ColumnMeta c) {
        String base = c.getOriginalTypeName() != null ? c.getOriginalTypeName() : "VARCHAR";
        if (base.contains("(")) {
            return base;
        }
        if (c.getCharMaxLength() != null && c.getCharMaxLength() > 0
                && base.toUpperCase(Locale.ROOT).contains("CHAR")) {
            return base + "(" + c.getCharMaxLength() + ")";
        }
        if (c.getPrecision() != null && c.getPrecision() > 0
                && (base.toUpperCase(Locale.ROOT).contains("DEC") || base.toUpperCase(Locale.ROOT).contains("NUM"))) {
            return c.getScale() != null
                    ? base + "(" + c.getPrecision() + "," + c.getScale() + ")"
                    : base + "(" + c.getPrecision() + ")";
        }
        return base;
    }

    private static String createTargetTable(TableMeta source, String targetSchema, DDLGenerator generator) {
        // 源元数据可能被复用。目标库为空时也必须按用户选定的命名空间创建，不能从源表推断。
        if (generator instanceof PostgreSQLDDLGenerator) {
            return ((PostgreSQLDDLGenerator) generator).generatePhysicalCreateTable(source, targetSchema);
        }
        TableMeta t = TableMeta.builder().schemaName(targetSchema).tableName(source.getTableName())
                .comment(source.getComment()).columns(source.getColumns()).primaryKey(source.getPrimaryKey())
                .indexes(source.getIndexes()).constraints(source.getConstraints()).estimatedRowCount(source.getEstimatedRowCount())
                .build();
        if (generator != null) return generator.generateCreateTable(t);
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(quoteActualTable(targetSchema, t.getTableName(), "POSTGRESQL")).append(" (\n");
        if (t.getColumns() != null) {
            for (int i = 0; i < t.getColumns().size(); i++) {
                ColumnMeta c = t.getColumns().get(i);
                sb.append("  ").append(quoteActual(c.getColumnName(), "POSTGRESQL")).append(" ").append(formatColType(c));
                if (!c.isNullable()) sb.append(" NOT NULL");
                if (i < t.getColumns().size() - 1) sb.append(",");
                sb.append("\n");
            }
        }
        sb.append(");");
        return sb.toString();
    }
}
