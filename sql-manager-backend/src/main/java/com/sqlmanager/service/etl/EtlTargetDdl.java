package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;

/** Pure planning for a missing JDBC target. Existing tables always use inspected metadata. */
final class EtlTargetDdl {
    private static final int MYSQL_MAX_ROW = 65535;
    private static final int MYSQL_MAX_KEY = 3072;
    // Default 16 KiB InnoDB pages: leave room for the record header, transaction data and page directory.
    private static final int MYSQL_INLINE_BUDGET = 8000;
    // Default 8 KiB PostgreSQL pages: reserve the index tuple header and padding in the btree limit.
    private static final int PG_KEY_BUDGET = 2672;

    private EtlTargetDdl() { }

    static ObjectNode plan(String dialect, String namespace, String table, ArrayNode fields, JsonNode primaryKeys) {
        boolean mysql = "MYSQL".equals(dialect);
        if (!mysql && !"POSTGRESQL".equals(dialect)) throw unsupported();
        identifier(namespace, mysql);
        identifier(table, mysql);
        try {
            EtlFileSchema.validateFields(fields);
        } catch (EtlGraphContract.ContractException ex) {
            if ("ETL_FILE_TYPE_UNAVAILABLE".equals(ex.getCode())) throw unsupported();
            throw invalid();
        }
        if (primaryKeys == null || !primaryKeys.isArray() || primaryKeys.size() < 1 || primaryKeys.size() > 16) {
            throw invalid();
        }
        Set<String> keys = new LinkedHashSet<>();
        StringJoiner keySql = new StringJoiner(", ", "PRIMARY KEY (", ")");
        for (JsonNode key : primaryKeys) {
            String name = key.textValue();
            identifier(name, mysql);
            if (!keys.add(name)) throw invalid();
            keySql.add(EtlJdbcCompiler.quoted(dialect, name));
        }

        ObjectNode plan = JsonNodeFactory.instance.objectNode();
        ArrayNode columns = plan.putArray("columns");
        ArrayNode orderedKeys = plan.putArray("primaryKeys");
        keys.forEach(orderedKeys::add);
        StringJoiner definitions = new StringJoiner(", ");
        Set<String> names = new HashSet<>();
        int keyBytes = 0;
        int rowBytes = (fields.size() + 7) / 8;
        int inlineBytes = rowBytes;
        for (JsonNode field : fields) {
            String name = field.get("name").textValue();
            identifier(name, mysql);
            String folded = name.toUpperCase(Locale.ROOT);
            if (!names.add(folded) || systemColumn(folded, mysql)) throw invalid();
            boolean nullable = field.get("nullable").booleanValue();
            boolean key = keys.remove(name);
            if (key && nullable) throw missingKey();
            Column type = column(field, mysql);
            if (key) keyBytes += type.bytes + (mysql ? 0 : 8);
            if (mysql) {
                int prefix = !type.variable ? 0 : type.bytes <= 255 ? 1 : 2;
                rowBytes += type.bytes + prefix;
                // DYNAMIC can externalize large non-key values. Short values (<= 40 bytes)
                // may stay inline, as do all primary-key parts and short variable columns.
                boolean spillable = !key && type.variable && type.bytes > 255;
                inlineBytes += (spillable ? 40 : type.bytes) + prefix;
            }
            definitions.add(EtlJdbcCompiler.quoted(dialect, name) + " " + type.declaration + (nullable ? " NULL" : " NOT NULL"));
            columns.addObject().put("name", name).put("sqlType", type.sqlType).put("typeName", type.typeName)
                    .put("precision", type.precision).put("scale", type.scale).put("nullable", nullable)
                    .put("autoIncrement", false).put("generated", false).put("defaultPresent", false)
                    .put("unsigned", false).put("type", field.get("type").textValue());
        }
        if (!keys.isEmpty()) throw missingKey();
        if (keyBytes > (mysql ? MYSQL_MAX_KEY : PG_KEY_BUDGET)) throw unsupported();
        if (mysql && (rowBytes > MYSQL_MAX_ROW || inlineBytes > MYSQL_INLINE_BUDGET)) throw unsupported();
        definitions.add(keySql.toString());
        return plan.put("ddl", "CREATE TABLE " + EtlJdbcCompiler.quoted(dialect, namespace) + "."
                + EtlJdbcCompiler.quoted(dialect, table) + " (" + definitions + ")"
                + (mysql ? " ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin" : ""));
    }

    /** The worker applies the opt-in naming rules to mapped outputs even when the table exists. */
    static void validateNames(String dialect, String namespace, String table, ArrayNode fields) {
        boolean mysql = "MYSQL".equals(dialect);
        if (!mysql && !"POSTGRESQL".equals(dialect)) throw unsupported();
        identifier(namespace, mysql);
        identifier(table, mysql);
        Set<String> folded = new HashSet<>();
        for (JsonNode field : fields) {
            String name = field.path("name").textValue();
            identifier(name, mysql);
            if (!folded.add(name.toLowerCase(Locale.ROOT)) || systemColumn(name.toUpperCase(Locale.ROOT), mysql)) {
                throw invalid();
            }
        }
    }

    private static void identifier(String name, boolean mysql) {
        if (name == null || name.isEmpty() || name.length() > 64
                || (!mysql && name.getBytes(StandardCharsets.UTF_8).length > 63)) throw invalid();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '_' && !Character.isLetter(c) && !(i > 0 && Character.isDigit(c))) throw invalid();
        }
    }

    private static boolean systemColumn(String name, boolean mysql) {
        if (mysql) return "DB_ROW_ID".equals(name) || "DB_TRX_ID".equals(name) || "DB_ROLL_PTR".equals(name);
        return "TABLEOID".equals(name) || "CTID".equals(name) || "XMIN".equals(name) || "XMAX".equals(name)
                || "CMIN".equals(name) || "CMAX".equals(name);
    }

    private static Column column(JsonNode field, boolean mysql) {
        String type = field.get("type").textValue();
        switch (type) {
            case "INT64":
                return new Column("BIGINT", Types.BIGINT, mysql ? "BIGINT" : "int8", 19, 0, 8, false);
            case "BOOLEAN":
                return new Column(mysql ? "BIT(1)" : "BOOLEAN", Types.BIT, mysql ? "BIT" : "bool", 1, 0, 1, false);
            case "DATE":
                return new Column("DATE", Types.DATE, mysql ? "DATE" : "date", mysql ? 10 : 13, 0, 4, false);
            case "DECIMAL":
                int precision = field.get("precision").intValue();
                int scale = field.get("scale").intValue();
                if (mysql && (precision > 65 || scale > 30)) throw unsupported();
                String number = mysql ? "DECIMAL" : "NUMERIC";
                // Upper bound for packed digits and numeric header, not the JDBC precision.
                int bytes = mysql ? (precision + 1) / 2 + 2 : (precision + 1) / 2 + 12;
                return new Column(number + "(" + precision + "," + scale + ")", mysql ? Types.DECIMAL : Types.NUMERIC,
                        mysql ? "DECIMAL" : "numeric", precision, scale, bytes, false);
            case "STRING":
                int chars = field.get("maxLength").intValue();
                if (mysql && chars > MYSQL_MAX_ROW / 4) throw unsupported();
                return new Column("VARCHAR(" + chars + ")", Types.VARCHAR, mysql ? "VARCHAR" : "varchar", chars, 0, chars * 4, true);
            case "BINARY":
                int length = field.get("maxLength").intValue();
                if (mysql && length > MYSQL_MAX_ROW) throw unsupported();
                return mysql ? new Column("VARBINARY(" + length + ")", Types.VARBINARY, "VARBINARY", length, 0, length, true)
                        : new Column("BYTEA", Types.BINARY, "bytea", Integer.MAX_VALUE, 0, length, true);
            case "TIME":
            case "LOCAL_DATETIME":
            case "INSTANT":
                return temporal(type, field.get("fractionalSecondPrecision").intValue(), mysql);
            default:
                throw unsupported();
        }
    }

    private static Column temporal(String type, int digits, boolean mysql) {
        if (digits > 6) throw unsupported();
        boolean time = "TIME".equals(type);
        boolean instant = "INSTANT".equals(type);
        String declaration = (time ? "TIME" : mysql && !instant ? "DATETIME" : "TIMESTAMP") + "(" + digits + ")";
        // Connector/J 8.0.33 encodes the fraction in COLUMN_SIZE. pgjdbc 42.7.1 reserves
        // a second display digit for precision 1 and six more characters for the UTC offset.
        int fraction = digits == 0 ? 0 : 1 + (mysql ? digits : Math.max(2, digits));
        int base = time ? 8 : mysql ? 19 : instant ? 28 : 22;
        String name = mysql ? (time ? "TIME" : instant ? "TIMESTAMP" : "DATETIME")
                : (time ? "time" : instant ? "timestamptz" : "timestamp");
        if (!mysql && instant) declaration += " WITH TIME ZONE";
        return new Column(declaration, time ? Types.TIME : Types.TIMESTAMP, name, base + fraction, mysql ? 0 : digits, 8, false);
    }

    private static final class Column {
        final String declaration, typeName;
        final int sqlType, precision, scale, bytes;
        final boolean variable;

        Column(String declaration, int sqlType, String typeName, int precision, int scale, int bytes, boolean variable) {
            this.declaration = declaration;
            this.sqlType = sqlType;
            this.typeName = typeName;
            this.precision = precision;
            this.scale = scale;
            this.bytes = bytes;
            this.variable = variable;
        }
    }

    private static EtlFlowException invalid() {
        return new EtlFlowException("ETL_TABLE_CREATION_INVALID", 422);
    }

    private static EtlFlowException missingKey() {
        return new EtlFlowException("ETL_PRIMARY_KEY_MAPPING_REQUIRED", 422);
    }

    private static EtlFlowException unsupported() {
        return new EtlFlowException("ETL_TABLE_CREATION_UNSUPPORTED", 422);
    }
}
