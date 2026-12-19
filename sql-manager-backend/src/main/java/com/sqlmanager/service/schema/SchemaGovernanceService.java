package com.sqlmanager.service.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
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
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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

        List<TableMeta> srcTables = loadFullTables(srcDs, req.getSourceSchema());
        List<TableMeta> dstTables = loadFullTables(dstDs, req.getTargetSchema());

        DDLGenerator generator = safeGenerator(dstDs.getDbType());
        Map<String, Object> diff = computeSchemaDiff(srcTables, dstTables, dstDs.getDbType(), generator);
        diff.put("sourceDatasourceName", srcDs.getName());
        diff.put("targetDatasourceName", dstDs.getName());
        diff.put("sourceSchema", req.getSourceSchema());
        diff.put("targetSchema", req.getTargetSchema());
        return diff;
    }

    /**
     * Pure deterministic schema diff & incremental DDL generator.
     */
    public Map<String, Object> computeSchemaDiff(List<TableMeta> srcTables, List<TableMeta> dstTables,
                                                 String targetDbType, DDLGenerator generator) {
        Map<String, TableMeta> srcMap = indexByLowerName(srcTables);
        Map<String, TableMeta> dstMap = indexByLowerName(dstTables);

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
                String createDdl = generator != null
                        ? generator.generateCreateTable(src)
                        : buildFallbackCreateTable(src);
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
                diffColumns(src, dst, targetDbType, generator, colChanges, alterDdls);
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

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("targetDbType", targetDbType);
        result.put("addedTableCount", addedCount);
        result.put("droppedTableCount", droppedCount);
        result.put("modifiedTableCount", modifiedCount);
        result.put("tables", tableDiffs);
        result.put("ddlStatements", ddlStatements);
        result.put("combinedDdl", String.join("\n\n", ddlStatements));
        return result;
    }

    public Map<String, Object> generateDictionary(Long datasourceId, String schemaName, String format) throws Exception {
        DataSource ds = requireDataSource(datasourceId);
        List<TableMeta> tables = loadFullTables(ds, schemaName);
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
        List<TableMeta> tables = loadFullTables(ds, schemaName);
        List<ForeignKeyEdge> fks = new ArrayList<>();
        try (Connection conn = connectionFactory.getConnection(ds)) {
            DatabaseMetaData meta = conn.getMetaData();
            String catalog = conn.getCatalog();
            for (TableMeta t : tables) {
                try (ResultSet rs = meta.getImportedKeys(catalog, schemaName, t.getTableName())) {
                    while (rs.next()) {
                        String fkName = rs.getString("FK_NAME");
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String pkTable = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        if (pkTable != null && fkCol != null) {
                            fks.add(new ForeignKeyEdge(
                                    fkName == null ? t.getTableName() + "_" + fkCol : fkName,
                                    t.getTableName(), fkCol, pkTable, pkCol));
                        }
                    }
                } catch (Exception ignored) {
                    // Some drivers/tables do not expose imported keys
                }
            }
        }
        Map<String, Object> graph = buildErGraph(tables, fks);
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

    private void diffColumns(TableMeta src, TableMeta dst, String targetDbType, DDLGenerator generator,
                             List<Map<String, Object>> colChanges, List<String> alterDdls) {
        Map<String, ColumnMeta> srcCols = indexColumns(src.getColumns());
        Map<String, ColumnMeta> dstCols = indexColumns(dst.getColumns());
        String qTable = quote(generator, src.getTableName());
        boolean isPg = targetDbType != null && targetDbType.toUpperCase(Locale.ROOT).contains("POSTGRES");

        for (Map.Entry<String, ColumnMeta> e : srcCols.entrySet()) {
            ColumnMeta sc = e.getValue();
            ColumnMeta dc = dstCols.get(e.getKey());
            if (dc == null) {
                Map<String, Object> ch = new LinkedHashMap<>();
                ch.put("columnName", sc.getColumnName());
                ch.put("changeType", "ADDED");
                ch.put("afterType", formatColType(sc));
                colChanges.add(ch);
                alterDdls.add("ALTER TABLE " + qTable + " ADD COLUMN " + quote(generator, sc.getColumnName())
                        + " " + formatColType(sc) + (sc.isNullable() ? "" : " NOT NULL") + ";");
            } else {
                String sType = formatColType(sc);
                String dType = formatColType(dc);
                if (!sType.equalsIgnoreCase(dType) || sc.isNullable() != dc.isNullable()) {
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("columnName", sc.getColumnName());
                    ch.put("changeType", "MODIFIED");
                    ch.put("beforeType", dType + (dc.isNullable() ? " NULL" : " NOT NULL"));
                    ch.put("afterType", sType + (sc.isNullable() ? " NULL" : " NOT NULL"));
                    colChanges.add(ch);
                    if (isPg) {
                        alterDdls.add("ALTER TABLE " + qTable + " ALTER COLUMN " + quote(generator, sc.getColumnName())
                                + " TYPE " + sType + ";");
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
                ch.put("beforeType", formatColType(dc));
                colChanges.add(ch);
                alterDdls.add("-- REVIEW BEFORE EXECUTE: ALTER TABLE " + qTable
                        + " DROP COLUMN " + quote(generator, dc.getColumnName()) + ";");
            }
        }
    }

    private List<TableMeta> loadFullTables(DataSource ds, String schemaName) throws Exception {
        MetadataExtractor extractor = metadataExtractorFactory.getExtractor(ds.getDbType());
        List<TableMeta> result = new ArrayList<>();
        try (Connection conn = connectionFactory.getConnection(ds)) {
            String effectiveSchema = (schemaName == null || schemaName.trim().isEmpty())
                    ? ds.getDbName()
                    : schemaName.trim();
            List<TableMeta> summaries = extractor.extractTables(conn, effectiveSchema);
            for (TableMeta t : summaries) {
                TableMeta full = extractor.extractFullTable(conn, effectiveSchema, t.getTableName());
                if (full != null) {
                    result.add(full);
                }
            }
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
        Map<String, Object> inspection = inspectDdlStatements(statements);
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

        DataSource targetDs = requireDataSource(datasourceId);

        // 1. Capture pre-execution schema baseline snapshot
        List<TableMeta> preSnapshot;
        try {
            preSnapshot = loadFullTables(targetDs, normalizedSchema);
        } catch (Exception ex) {
            log.warn("Pre-DDL metadata snapshot fell back to empty table list: {}", ex.getMessage());
            preSnapshot = Collections.emptyList();
        }
        String baselineId = UUID.randomUUID().toString();
        String snapshotJson = JSON.writeValueAsString(preSnapshot);
        String ddlJoined = String.join(";\n", statements);
        persistBaseline(baselineId, datasourceId, normalizedSchema, snapshotJson, ddlJoined,
                operatorId == null ? 0L : operatorId);

        // 2. Execute DDL statements on real target JDBC connection
        int executedCount = 0;
        List<String> executedStatements = new ArrayList<>();
        try (Connection conn = connectionFactory.getConnection(targetDs)) {
            if (!normalizedSchema.isEmpty()) {
                try {
                    conn.setSchema(normalizedSchema);
                } catch (Exception ignored) {
                    // Some JDBC drivers do not support setSchema
                }
            }
            for (int i = 0; i < statements.size(); i++) {
                String sql = statements.get(i);
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(60);
                    stmt.execute(sql);
                    executedCount++;
                    executedStatements.add(sql);
                } catch (Exception ex) {
                    recordDdlAudit(operatorId, datasourceId, normalizedSchema, baselineId,
                            executedCount, statements.size(), destructive, "FAILED: " + ex.getMessage());
                    throw new IllegalStateException("DDL_EXECUTION_FAILED at statement #" + (i + 1)
                            + " (" + sql + "): " + ex.getMessage(), ex);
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

    public static Map<String, Object> inspectDdlStatements(List<String> statements) {
        List<String> warnings = new ArrayList<>();
        boolean destructive = false;
        for (String sql : statements) {
            String normalized = sql == null ? "" : sql.replaceAll("\\s+", " ").trim();
            if (DESTRUCTIVE_DDL_PATTERN.matcher(normalized).find()) {
                destructive = true;
                warnings.add("DESTRUCTIVE_DDL: " + sql);
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("statementCount", statements.size());
        map.put("destructive", destructive);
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

    private static Map<String, TableMeta> indexByLowerName(List<TableMeta> tables) {
        Map<String, TableMeta> map = new LinkedHashMap<>();
        if (tables != null) {
            for (TableMeta t : tables) {
                if (t != null && t.getTableName() != null) {
                    map.put(t.getTableName().toLowerCase(Locale.ROOT), t);
                }
            }
        }
        return map;
    }

    private static Map<String, ColumnMeta> indexColumns(List<ColumnMeta> cols) {
        Map<String, ColumnMeta> map = new LinkedHashMap<>();
        if (cols != null) {
            for (ColumnMeta c : cols) {
                if (c != null && c.getColumnName() != null) {
                    map.put(c.getColumnName().toLowerCase(Locale.ROOT), c);
                }
            }
        }
        return map;
    }

    private static String quote(DDLGenerator generator, String ident) {
        return generator != null ? generator.quoteIdentifier(ident) : "\"" + ident + "\"";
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

    private static String buildFallbackCreateTable(TableMeta t) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE \"").append(t.getTableName()).append("\" (\n");
        if (t.getColumns() != null) {
            for (int i = 0; i < t.getColumns().size(); i++) {
                ColumnMeta c = t.getColumns().get(i);
                sb.append("  \"").append(c.getColumnName()).append("\" ").append(formatColType(c));
                if (!c.isNullable()) sb.append(" NOT NULL");
                if (i < t.getColumns().size() - 1) sb.append(",");
                sb.append("\n");
            }
        }
        sb.append(");");
        return sb.toString();
    }
}
