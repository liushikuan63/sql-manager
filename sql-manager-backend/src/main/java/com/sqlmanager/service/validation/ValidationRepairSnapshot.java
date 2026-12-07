package com.sqlmanager.service.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.util.SqlDialectUtil;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.validation.ValidationQueryScope;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.entity.MigrationTask;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

/** Bounded exact comparison for a single integer primary key and lossless scalar columns.
 * Sources must be quiescent and targets dedicated while preview/apply/verification run. */
@Component
public class ValidationRepairSnapshot {
    static final int ROW_LIMIT = 500;
    static final int CHANGE_LIMIT = 100;
    private final MetadataExtractorFactory metadata;
    private final ObjectMapper json;

    public ValidationRepairSnapshot(MetadataExtractorFactory metadata, ObjectMapper json) {
        this.metadata = metadata;
        this.json = json;
    }

    public ValidationRepairManifest inspect(Connection sourceConnection, Connection targetConnection,
                                             MigrationTask task, DataSource source, DataSource target) throws Exception {
        supportedDatabase(source.getDbType()); supportedDatabase(target.getDbType());
        requireTransactionalTable(sourceConnection, source, task.getSrcSchema(), task.getSrcTable());
        requireTransactionalTable(targetConnection, target, task.getDestSchema(), task.getDestTable());
        requireIsolatedTarget(targetConnection, target, task.getDestSchema(), task.getDestTable());
        List<ColumnMeta> src = metadata.getExtractor(source.getDbType())
                .extractColumns(sourceConnection, task.getSrcSchema(), task.getSrcTable());
        List<ColumnMeta> dest = metadata.getExtractor(target.getDbType())
                .extractColumns(targetConnection, task.getDestSchema(), task.getDestTable());
        if (src == null || dest == null || src.isEmpty() || src.size() > 64 || src.size() != dest.size()) unsupported();
        ValidationRepairManifest manifest = new ValidationRepairManifest();
        manifest.setTaskId(task.getId()); manifest.setExecutionGeneration(task.getExecutionGeneration());
        Map<String, ColumnMeta> targetByName = new LinkedHashMap<>();
        for (ColumnMeta column : dest) {
            if (targetByName.put(column.getColumnName(), column) != null) unsupported();
        }
        Set<String> sourceNames = new HashSet<>();
        for (ColumnMeta column : src) {
            if (!sourceNames.add(column.getColumnName())) unsupported();
            ColumnMeta to = targetByName.get(column.getColumnName());
            if (to == null || column.getJdbcType() == null || !column.getJdbcType().equals(to.getJdbcType())
                    || column.isNullable() != to.isNullable() || column.isPrimaryKey() != to.isPrimaryKey()
                    || to.isAutoIncrement()) unsupported();
            int jdbcType = column.getJdbcType();
            if (integer(jdbcType)) {
                if (!standardSignedInteger(column) || !standardSignedInteger(to)) unsupported();
            } else if (jdbcType == Types.DECIMAL || jdbcType == Types.NUMERIC) {
                if (!Objects.equals(column.getPrecision(), to.getPrecision())
                        || !Objects.equals(column.getScale(), to.getScale())) unsupported();
            } else if (jdbcType == Types.VARCHAR || jdbcType == Types.NVARCHAR) {
                if (!Objects.equals(column.getCharMaxLength(), to.getCharMaxLength())) unsupported();
            }
            if (jdbcType == Types.BIT) {
                requireSingleBit(sourceConnection, source, task.getSrcSchema(), task.getSrcTable(), column.getColumnName());
                requireSingleBit(targetConnection, target, task.getDestSchema(), task.getDestTable(), to.getColumnName());
            }
            if (!integer(jdbcType) && jdbcType != Types.DECIMAL && jdbcType != Types.NUMERIC
                    && jdbcType != Types.VARCHAR && jdbcType != Types.NVARCHAR && jdbcType != Types.BOOLEAN && jdbcType != Types.BIT) unsupported();
            ValidationRepairManifest.Column field = new ValidationRepairManifest.Column();
            field.setName(column.getColumnName()); field.setJdbcType(jdbcType);
            field.setPrecision(column.getPrecision() == null ? 0 : column.getPrecision());
            field.setScale(column.getScale() == null ? 0 : column.getScale());
            // Keep declaration capacity in the saved preview, including when both
            // endpoints change together before apply. Older previews invalidate.
            field.setCharMaxLength(column.getCharMaxLength());
            field.setNullable(column.isNullable()); field.setPrimaryKey(column.isPrimaryKey());
            manifest.getColumns().add(field);
            if (column.isPrimaryKey()) {
                if (manifest.getPrimaryKey() != null || !integer(jdbcType)) unsupported();
                manifest.setPrimaryKey(column.getColumnName());
            }
        }
        if (manifest.getPrimaryKey() == null) unsupported();
        String predicate = ValidationQueryScope.sourcePredicate(task, source.getDbType());
        SortedMap<BigInteger, List<ValidationRepairManifest.Cell>> sourceRows = rows(sourceConnection, source,
                task.getSrcSchema(), task.getSrcTable(), predicate, manifest.getColumns(), manifest.getPrimaryKey());
        SortedMap<BigInteger, List<ValidationRepairManifest.Cell>> targetRows = rows(targetConnection, target,
                task.getDestSchema(), task.getDestTable(), "", manifest.getColumns(), manifest.getPrimaryKey());
        manifest.setSourceHash(hash(sourceRows)); manifest.setTargetHash(hash(targetRows));
        manifest.setSourceRows(sourceRows.size()); manifest.setTargetRows(targetRows.size());
        SortedSet<BigInteger> keys = new TreeSet<>(sourceRows.keySet()); keys.addAll(targetRows.keySet());
        for (BigInteger key : keys) {
            List<ValidationRepairManifest.Cell> before = targetRows.get(key), after = sourceRows.get(key);
            if (Objects.equals(before, after)) continue;
            if (manifest.getChanges().size() >= CHANGE_LIMIT) throw new ValidationRepairException(422, "limitExceeded");
            ValidationRepairManifest.Change change = new ValidationRepairManifest.Change();
            change.setKey(key.toString()); change.setBefore(before); change.setAfter(after);
            change.setOperation(before == null ? "INSERT" : after == null ? "DELETE" : "UPDATE");
            manifest.getChanges().add(change);
        }
        return manifest;
    }

    private void requireTransactionalTable(Connection connection, DataSource source, String schema, String table) throws SQLException {
        String namespace = schema == null || schema.isEmpty()
                ? "MYSQL".equals(source.getDbType()) ? connection.getCatalog() : connection.getSchema() : schema;
        if ("MYSQL".equals(source.getDbType())) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT ENGINE FROM information_schema.tables WHERE table_schema=? AND table_name=? AND table_type='BASE TABLE'")) {
                statement.setString(1, namespace); statement.setString(2, table); statement.setQueryTimeout(60);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || !"InnoDB".equalsIgnoreCase(result.getString(1)) || result.next()) unsupported();
                }
            }
        } else {
            try (ResultSet result = connection.getMetaData().getTables(null, namespace, table, new String[]{"TABLE"})) {
                if (!result.next() || !table.equals(result.getString("TABLE_NAME")) || result.next()) unsupported();
            }
        }
    }

    /** PostgreSQL exposes BOOLEAN as JDBC BIT while the generic extractor leaves precision unset. */
    private void requireSingleBit(Connection connection, DataSource endpoint, String schema, String table, String column) throws SQLException {
        boolean mysql = "MYSQL".equals(endpoint.getDbType());
        String namespace = schema == null || schema.isEmpty() ? mysql ? connection.getCatalog() : connection.getSchema() : schema;
        DatabaseMetaData database = connection.getMetaData();
        String escape = database.getSearchStringEscape();
        try (ResultSet fields = database.getColumns(mysql ? namespace : null, mysql ? null : pattern(namespace, escape), pattern(table, escape), pattern(column, escape))) {
            if (!fields.next() || !table.equals(fields.getString("TABLE_NAME")) || !column.equals(fields.getString("COLUMN_NAME"))) unsupported();
            int width = fields.getInt("COLUMN_SIZE");
            if (fields.wasNull() || width != 1 || fields.next()) unsupported();
        }
    }

    private static String pattern(String identifier, String escape) {
        if (identifier == null || escape == null || escape.isEmpty()) return identifier;
        return identifier.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }

    /** Triggers, generated columns and foreign-key side effects exceed the one-table repair boundary. */
    private void requireIsolatedTarget(Connection connection, DataSource target, String schema, String table) throws SQLException {
        boolean mysql = "MYSQL".equals(target.getDbType());
        String namespace = schema == null || schema.isEmpty() ? mysql ? connection.getCatalog() : connection.getSchema() : schema;
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM information_schema.triggers WHERE event_object_schema=? AND event_object_table=?")) {
            statement.setString(1, namespace); statement.setString(2, table); statement.setQueryTimeout(60);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getLong(1) != 0L) unsupported();
            }
        }
        DatabaseMetaData database = connection.getMetaData();
        try (ResultSet imported = database.getImportedKeys(mysql ? namespace : null, mysql ? null : namespace, table);
             ResultSet exported = database.getExportedKeys(mysql ? namespace : null, mysql ? null : namespace, table)) {
            if (imported.next() || exported.next()) unsupported();
        }
        try (ResultSet columns = database.getColumns(mysql ? namespace : null, mysql ? null : namespace, table, null)) {
            while (columns.next()) if ("YES".equalsIgnoreCase(columns.getString("IS_GENERATEDCOLUMN"))) unsupported();
        }
    }

    public void apply(Connection connection, DataSource target, MigrationTask task,
                      ValidationRepairManifest manifest) throws SQLException {
        String table = SqlDialectUtil.quoteTableName(task.getDestSchema(), task.getDestTable(), target.getDbType());
        for (ValidationRepairManifest.Change change : manifest.getChanges()) {
            String sql;
            List<ValidationRepairManifest.Cell> values = new ArrayList<>();
            List<Integer> types = new ArrayList<>();
            if ("INSERT".equals(change.getOperation())) {
                sql = "INSERT INTO " + table + " (" + names(manifest.getColumns(), target.getDbType()) + ") VALUES ("
                        + String.join(",", Collections.nCopies(manifest.getColumns().size(), "?")) + ")";
                addValues(values, types, change.getAfter(), manifest.getColumns());
            } else {
                List<String> conditions = new ArrayList<>();
                for (int index = 0; index < manifest.getColumns().size(); index++) {
                    ValidationRepairManifest.Column column = manifest.getColumns().get(index);
                    ValidationRepairManifest.Cell value = change.getBefore().get(index);
                    conditions.add(SqlDialectUtil.quoteIdentifier(column.getName(), target.getDbType()) + (value.getValue() == null ? " IS NULL" : "=?"));
                    if (value.getValue() != null) { values.add(value); types.add(column.getJdbcType()); }
                }
                String predicate = String.join(" AND ", conditions);
                if ("DELETE".equals(change.getOperation())) sql = "DELETE FROM " + table + " WHERE " + predicate;
                else {
                    List<String> sets = new ArrayList<>();
                    List<ValidationRepairManifest.Cell> updates = new ArrayList<>();
                    List<Integer> updateTypes = new ArrayList<>();
                    for (int index = 0; index < manifest.getColumns().size(); index++) {
                        ValidationRepairManifest.Column column = manifest.getColumns().get(index);
                        if (column.isPrimaryKey()) continue;
                        sets.add(SqlDialectUtil.quoteIdentifier(column.getName(), target.getDbType()) + "=?");
                        updates.add(change.getAfter().get(index)); updateTypes.add(column.getJdbcType());
                    }
                    updates.addAll(values); updateTypes.addAll(types); values = updates; types = updateTypes;
                    sql = "UPDATE " + table + " SET " + String.join(",", sets) + " WHERE " + predicate;
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(60);
                for (int index = 0; index < values.size(); index++) bind(statement, index + 1, values.get(index), types.get(index));
                if (statement.executeUpdate() != 1) throw new ValidationRepairException(409, "snapshotChanged");
            }
        }
    }

    private SortedMap<BigInteger, List<ValidationRepairManifest.Cell>> rows(Connection connection, DataSource source,
                  String schema, String table, String predicate, List<ValidationRepairManifest.Column> columns, String primaryKey) throws SQLException {
        String sql = "SELECT " + names(columns, source.getDbType()) + " FROM "
                + SqlDialectUtil.quoteTableName(schema, table, source.getDbType()) + ValidationQueryScope.where(predicate)
                + " ORDER BY " + SqlDialectUtil.quoteIdentifier(primaryKey, source.getDbType());
        SortedMap<BigInteger, List<ValidationRepairManifest.Cell>> rows = new TreeMap<>();
        int keyIndex = 0;
        for (int index = 0; index < columns.size(); index++) if (columns.get(index).isPrimaryKey()) keyIndex = index;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setMaxRows(ROW_LIMIT + 1); statement.setQueryTimeout(60);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    if (rows.size() >= ROW_LIMIT) throw new ValidationRepairException(422, "limitExceeded");
                    List<ValidationRepairManifest.Cell> values = new ArrayList<>();
                    for (int index = 0; index < columns.size(); index++) values.add(cell(result, index + 1, columns.get(index).getJdbcType()));
                    String key = values.get(keyIndex).getValue();
                    if (key == null || rows.put(new BigInteger(key), values) != null) unsupported();
                }
            }
        }
        return rows;
    }

    private ValidationRepairManifest.Cell cell(ResultSet row, int index, int type) throws SQLException {
        ValidationRepairManifest.Cell cell = new ValidationRepairManifest.Cell();
        if (integer(type) || type == Types.DECIMAL || type == Types.NUMERIC) {
            BigDecimal value = row.getBigDecimal(index);
            cell.setType(integer(type) ? "INTEGER" : "DECIMAL");
            if (value != null) cell.setValue(integer(type) ? value.toBigIntegerExact().toString() : value.stripTrailingZeros().toPlainString());
        } else if (type == Types.BOOLEAN || type == Types.BIT) {
            cell.setType("BOOLEAN"); boolean value = row.getBoolean(index);
            if (!row.wasNull()) cell.setValue(Boolean.toString(value));
        } else {
            cell.setType("STRING"); String value = row.getString(index);
            if (value != null && value.length() > 16384) throw new ValidationRepairException(422, "limitExceeded");
            cell.setValue(value);
        }
        return cell;
    }

    private static void addValues(List<ValidationRepairManifest.Cell> values, List<Integer> types,
                                  List<ValidationRepairManifest.Cell> row, List<ValidationRepairManifest.Column> columns) {
        values.addAll(row); for (ValidationRepairManifest.Column column : columns) types.add(column.getJdbcType());
    }

    private static void bind(PreparedStatement statement, int index, ValidationRepairManifest.Cell cell, int type) throws SQLException {
        if (cell.getValue() == null) statement.setNull(index, type);
        else if ("INTEGER".equals(cell.getType()) || "DECIMAL".equals(cell.getType())) statement.setBigDecimal(index, new BigDecimal(cell.getValue()));
        else if ("BOOLEAN".equals(cell.getType())) statement.setBoolean(index, Boolean.parseBoolean(cell.getValue()));
        else statement.setString(index, cell.getValue());
    }

    private String names(List<ValidationRepairManifest.Column> columns, String type) {
        return columns.stream().map(column -> SqlDialectUtil.quoteIdentifier(column.getName(), type)).collect(Collectors.joining(","));
    }

    public String hash(Object value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(value).getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(); for (byte part : digest) result.append(String.format("%02x", part & 255));
            return result.toString();
        } catch (Exception failure) { throw new ValidationRepairException(503, "unavailable"); }
    }

    /** Vendor display widths are not integer ranges. Unknown or unsigned declarations fail closed. */
    private static boolean standardSignedInteger(ColumnMeta column) {
        if (column.getOriginalTypeName() == null) return false;
        String declaration = column.getOriginalTypeName().trim().toUpperCase(Locale.ROOT)
                .replaceFirst("\\s*\\(\\s*[0-9]+\\s*\\)\\s*$", "");
        switch (column.getJdbcType()) {
            case Types.TINYINT: return "TINYINT".equals(declaration);
            case Types.SMALLINT: return "SMALLINT".equals(declaration) || "INT2".equals(declaration);
            // MySQL MEDIUMINT is 24-bit despite JDBC INTEGER, so it cannot use this 32-bit range.
            case Types.INTEGER: return "INT".equals(declaration) || "INTEGER".equals(declaration) || "INT4".equals(declaration);
            case Types.BIGINT: return "BIGINT".equals(declaration) || "INT8".equals(declaration);
            default: return false;
        }
    }

    private static boolean integer(int type) { return type == Types.TINYINT || type == Types.SMALLINT || type == Types.INTEGER || type == Types.BIGINT; }
    private static void supportedDatabase(String type) { if (!"MYSQL".equals(type) && !"POSTGRESQL".equals(type)) unsupported(); }
    private static void unsupported() { throw new ValidationRepairException(422, "unsupported"); }
}
