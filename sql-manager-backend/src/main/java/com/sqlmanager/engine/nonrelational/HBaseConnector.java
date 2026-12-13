package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HBase 非关系型连接器（HBase REST / Stargate 协议，实测 HBase 2.1.3）。
 *
 * <p>键空间 = namespace + table + rowkey + column family；指纹 = rowkey 有序哈希前 N；
 * 抽样 = 前 K 行所有列的并集。HBase 没有二级索引与 JOIN，DDL 只创建表与列族。</p>
 *
 * <p>实测要点（与直觉不同处）：</p>
 * <ul>
 *   <li>`GET /tables` 在 2.1.3 不存在（404），列表在 `GET /`；</li>
 *   <li>`GET /status/cluster` 在 2.1.3 不存在，版本在 `GET /version/cluster`；</li>
 *   <li>`GET /{table}/schema` 返回 JSON（ColumnSchema 数组），不是 XML；</li>
 *   <li>扫描用 `GET /{table}/*`；`GET /{table}/scan` 是 404；</li>
 *   <li>CellSet 里 `column` 与 `$` 都是 base64。</li>
 * </ul>
 */
public class HBaseConnector extends AbstractNonRelationalConnector {

    @Override
    public String getDbType() {
        return "HBASE";
    }

    private HttpHeaders headers() {
        HttpHeaders headers = jsonHeaders();
        headers.setAccept(java.util.Collections.singletonList(
                org.springframework.http.MediaType.APPLICATION_JSON));
        return headers;
    }

    @Override
    public Map<String, String> testConnection(DataSource ds, String secret) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, Object> body = getJson(baseUrl(ds) + "/version/cluster", headers());
        result.put("product", "Apache HBase");
        Object version = body.get("Version");
        result.put("version", version == null ? "unknown" : String.valueOf(version));
        result.put("protocol", "rest");
        return result;
    }

    @Override
    public List<String> listSchemas(DataSource ds, String secret) {
        List<String> namespaces = new ArrayList<>();
        Map<String, Object> body = getJson(baseUrl(ds) + "/namespaces", headers());
        Object raw = body.get("Namespace");
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                namespaces.add(String.valueOf(item));
            }
        }
        if (namespaces.isEmpty()) namespaces.add("default");
        return namespaces;
    }

    @Override
    public List<Map<String, Object>> listTables(DataSource ds, String secret, String schema) {
        List<Map<String, Object>> tables = new ArrayList<>();
        Map<String, Object> body = getJson(baseUrl(ds) + "/", headers());
        Object raw = body.get("table");
        if (!(raw instanceof List)) return tables;
        String prefix = (schema == null || schema.isEmpty() || "default".equals(schema))
                ? null : schema + ":";
        for (Object item : (List<?>) raw) {
            if (!(item instanceof Map)) continue;
            String name = String.valueOf(((Map<?, ?>) item).get("name"));
            if (prefix != null && !name.startsWith(prefix)) continue;
            tables.add(table(name, "table", null));
        }
        return tables;
    }

    @Override
    public List<Map<String, Object>> listColumns(DataSource ds, String secret, String schema, String table) {
        List<Map<String, Object>> columns = new ArrayList<>();
        Map<String, Object> body = getJson(baseUrl(ds) + "/" + table + "/schema", headers());
        Object raw = body.get("ColumnSchema");
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                if (!(item instanceof Map)) continue;
                String name = String.valueOf(((Map<?, ?>) item).get("name"));
                // HBase 的列族名可能带参数后缀，如 info:{VERSIONS=>1}
                int brace = name.indexOf('{');
                if (brace > 0) name = name.substring(0, brace).trim();
                columns.add(column(name, "columnFamily", false, true));
            }
        }
        if (columns.isEmpty()) {
            columns.add(column("info", "columnFamily", false, true));
        }
        // rowkey 是隐式主键，必须在列清单里显式声明，否则 UI 无法选时间/键字段。
        columns.add(0, column("rowkey", "rowkey", true, false));
        return columns;
    }

    @Override
    public String generateDdl(TableMeta table) {
        return "create '" + table.getTableName() + "', {NAME => 'info', VERSIONS => 1}";
    }

    @Override
    public int copyData(DataSource ds, String secret, String schema, String sourceTable, String targetTable) {
        Map<String, Object> cellSet = getJson(baseUrl(ds) + "/" + sourceTable + "/*", headers());
        Object rawRows = cellSet.get("Row");
        if (!(rawRows instanceof List)) return 0;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : (List<?>) rawRows) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> row = (Map<?, ?>) item;
            String key = String.valueOf(row.get("key"));
            Object rawCells = row.get("Cell");
            if (!(rawCells instanceof List)) continue;
            List<Map<String, Object>> cells = new ArrayList<>();
            for (Object cellItem : (List<?>) rawCells) {
                if (!(cellItem instanceof Map)) continue;
                Map<?, ?> cell = (Map<?, ?>) cellItem;
                Map<String, Object> converted = new LinkedHashMap<>();
                // CellSet 的 column 与 $ 均为 base64，必须原样透传；解码后回写会 500。
                converted.put("column", String.valueOf(cell.get("column")));
                converted.put("$", String.valueOf(cell.get("$")));
                if (cell.get("timestamp") != null) {
                    converted.put("timestamp", cell.get("timestamp"));
                }
                cells.add(converted);
            }
            Map<String, Object> targetRow = new LinkedHashMap<>();
            targetRow.put("key", key);
            targetRow.put("Cell", cells);
            rows.add(targetRow);
        }
        if (rows.isEmpty()) return 0;
        // HBase REST 的写入是单行粒度：PUT /{table}/{rowkey}，body 为只含该行的 CellSet。
        // 不能把多行塞进 /{table}/1 一次提交，实测会 500。
        for (Map<String, Object> row : rows) {
            Map<String, Object> single = new LinkedHashMap<>();
            single.put("Row", java.util.Collections.singletonList(row));
            putJson(baseUrl(ds) + "/" + targetTable + "/" + encodeRowKey(String.valueOf(row.get("key"))),
                    headers(), single);
        }
        return rows.size();
    }

    private String encodeRowKey(String key) {
        try {
            return java.net.URLEncoder.encode(key, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return key;
        }
    }

    private String decodeBase64(String value) {
        try {
            return new String(java.util.Base64.getDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return value;
        }
    }

    @Override
    public Map<String, String> describeCapabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        caps.put("keySpace", "namespace + table + rowkey + column family");
        caps.put("fingerprint", "ordered rowkey hash (first N)");
        caps.put("sampling", "first N rows, union of columns");
        caps.put("ddl", "create table + column families");
        caps.put("transaction", "per-row atomic; no cross-row transactions");
        return caps;
    }

    @Override
    public String getSupportedLevel() {
        return "L1";
    }
}
