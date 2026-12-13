package com.sqlmanager.service.schema;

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
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Schema Governance Service (P4-B2):
 * - Cross-datasource / cross-schema Diff with target-dialect incremental DDL generation
 * - Data Dictionary export (JSON / Markdown)
 * - ER Graph extraction (Vue Flow compatible nodes + FK edges)
 */
@Slf4j
@Service
public class SchemaGovernanceService {

    private final DataSourceMapper dataSourceMapper;
    private final JdbcConnectionFactory connectionFactory;
    private final MetadataExtractorFactory metadataExtractorFactory;
    private final DDLGeneratorFactory ddlGeneratorFactory;

    public SchemaGovernanceService(DataSourceMapper dataSourceMapper,
                                   JdbcConnectionFactory connectionFactory,
                                   MetadataExtractorFactory metadataExtractorFactory,
                                   DDLGeneratorFactory ddlGeneratorFactory) {
        this.dataSourceMapper = dataSourceMapper;
        this.connectionFactory = connectionFactory;
        this.metadataExtractorFactory = metadataExtractorFactory;
        this.ddlGeneratorFactory = ddlGeneratorFactory;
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
