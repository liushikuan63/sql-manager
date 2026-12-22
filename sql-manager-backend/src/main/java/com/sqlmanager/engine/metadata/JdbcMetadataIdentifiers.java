package com.sqlmanager.engine.metadata;

import java.sql.ResultSet;
import java.sql.SQLException;

/** JDBC 的 schema/table/column pattern 需要转义，catalog、主外键等精确参数则必须保留原名。 */
public final class JdbcMetadataIdentifiers {
    private JdbcMetadataIdentifiers() { }

    public static String pattern(String name, String escape) {
        if (name == null || escape == null || escape.isEmpty()) return name;
        return name.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }

    /** 只引用已从元数据核实的物理名称，不应用跨库迁移的大小写折叠规则。 */
    public static String quoteActual(String name, String dbType) {
        String delimiter;
        if ("POSTGRESQL".equals(dbType)) delimiter = "\"";
        else if ("MYSQL".equals(dbType)) delimiter = "`";
        else throw new IllegalArgumentException("Unsupported identifier dialect");
        return delimiter + name.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    public static String quoteActualTable(String namespace, String table, String dbType) {
        return (namespace == null || namespace.isEmpty() ? "" : quoteActual(namespace, dbType) + ".")
                + quoteActual(table, dbType);
    }

    /** 即使驱动未提供转义符或忽略了 pattern，也只接受请求的实际标识符。 */
    public static boolean matches(ResultSet row, String catalog, String schema, String table) throws SQLException {
        return (catalog == null || catalog.equals(row.getString("TABLE_CAT")))
                && (schema == null || schema.equals(row.getString("TABLE_SCHEM")))
                && (table == null || table.equals(row.getString("TABLE_NAME")));
    }
}
