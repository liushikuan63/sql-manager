package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch 非关系型连接器（REST 协议）。
 *
 * <p>键空间 = 索引；指纹 = 索引文档数 + _id 有序哈希前 N；抽样 = _search 前 K 条文档的 mapping 字段并集。</p>
 */
public class ElasticsearchConnector extends AbstractNonRelationalConnector {

    @Override
    public String getDbType() {
        return "ELASTICSEARCH";
    }

    private HttpHeaders headers(DataSource ds, String secret) {
        HttpHeaders headers = jsonHeaders();
        if (ds.getUsername() != null && !ds.getUsername().isEmpty()) {
            headers.setBasicAuth(ds.getUsername(), secret == null ? "" : secret);
        }
        return headers;
    }

    @Override
    public Map<String, String> testConnection(DataSource ds, String secret) {
        Map<String, Object> root = getJson(baseUrl(ds) + "/", headers(ds, secret));
        Map<String, String> result = new LinkedHashMap<>();
        result.put("product", "Elasticsearch");
        Map<String, Object> version = (Map<String, Object>) root.get("version");
        result.put("version", version == null ? "unknown" : String.valueOf(version.get("number")));
        result.put("protocol", "rest");
        return result;
    }

    @Override
    public List<String> listSchemas(DataSource ds, String secret) {
        // ES 是扁平索引空间，按 dbName 作为逻辑前缀；无前缀时返回单元素。
        String prefix = ds.getDbName();
        return Collections.singletonList(prefix == null || prefix.isEmpty() ? "_all" : prefix);
    }

    @Override
    public List<Map<String, Object>> listTables(DataSource ds, String secret, String schema) {
        List<Map<String, Object>> tables = new ArrayList<>();
        String url = baseUrl(ds) + "/_cat/indices?format=json&h=index,docs.count,store.size&s=index";
        ResponseEntity<List> response = restTemplate.exchange(url, HttpMethod.GET,
                new HttpEntity<>(headers(ds, secret)), List.class);
        List<Map<String, Object>> rows = response.getBody() == null
                ? Collections.emptyList() : response.getBody();
        String prefix = schema == null || "_all".equals(schema) ? null : schema;
        for (Map<String, Object> row : rows) {
            String index = String.valueOf(row.get("index"));
            if (index.startsWith(".")) continue; // 系统索引
            if (prefix != null && !prefix.isEmpty() && !index.startsWith(prefix)) continue;
            Map<String, Object> table = table(index, "index", null);
            table.put("rowCount", row.get("docs.count"));
            tables.add(table);
        }
        return tables;
    }

    @Override
    public List<Map<String, Object>> listColumns(DataSource ds, String secret, String schema, String table) {
        Map<String, Object> mapping = getJson(baseUrl(ds) + "/" + table + "/_mapping", headers(ds, secret));
        List<Map<String, Object>> columns = new ArrayList<>();
        Map<String, Object> indexNode = (Map<String, Object>) mapping.get(table);
        if (indexNode == null && !mapping.isEmpty()) {
            indexNode = (Map<String, Object>) mapping.values().iterator().next();
        }
        if (indexNode == null) return columns;
        Map<String, Object> mappings = (Map<String, Object>) indexNode.get("mappings");
        if (mappings == null) return columns;
        Map<String, Object> properties = (Map<String, Object>) mappings.get("properties");
        if (properties == null) return columns;
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            Map<String, Object> definition = (Map<String, Object>) entry.getValue();
            String type = String.valueOf(definition.get("type") == null ? "object" : definition.get("type"));
            columns.add(column(entry.getKey(), type, "_id".equals(entry.getKey()), true));
        }
        return columns;
    }

    @Override
    public String generateDdl(TableMeta table) {
        StringBuilder ddl = new StringBuilder();
        ddl.append("PUT /").append(table.getTableName()).append("\n{ \"mappings\": { \"properties\": {");
        List<ColumnMeta> columns = table.getColumns();
        for (int i = 0; i < columns.size(); i++) {
            ColumnMeta col = columns.get(i);
            if ("_id".equals(col.getColumnName())) continue;
            if (i > 0) ddl.append(',');
            ddl.append("\n  \"").append(col.getColumnName()).append("\": { \"type\": \"")
                    .append(toEsType(col.getOriginalTypeName())).append("\" }");
        }
        ddl.append("\n} } }");
        return ddl.toString();
    }

    private String toEsType(String sourceType) {
        if (sourceType == null) return "keyword";
        String type = sourceType.toLowerCase();
        if (type.contains("int") || type.contains("serial")) return "long";
        if (type.contains("decimal") || type.contains("numeric") || type.contains("double") || type.contains("float")) return "double";
        if (type.contains("date") || type.contains("time")) return "date";
        if (type.contains("bool")) return "boolean";
        if (type.contains("text") || type.contains("clob")) return "text";
        return "keyword";
    }

    @Override
    public int copyData(DataSource ds, String secret, String schema, String sourceTable, String targetTable) {
        int copied = 0;
        String searchUrl = baseUrl(ds) + "/" + sourceTable + "/_search?size=1000";
        Map<String, Object> searchResult = postJsonForMap(searchUrl, headers(ds, secret),
                Collections.singletonMap("query", Collections.singletonMap("match_all", new LinkedHashMap<>())));
        Map<String, Object> hits = (Map<String, Object>) searchResult.get("hits");
        if (hits == null) return 0;
        List<Map<String, Object>> documents = (List<Map<String, Object>>) hits.get("hits");
        if (documents == null || documents.isEmpty()) return 0;

        StringBuilder bulk = new StringBuilder();
        for (Map<String, Object> hit : documents) {
            String id = String.valueOf(hit.get("_id"));
            bulk.append("{\"index\":{\"_index\":\"").append(targetTable)
                    .append("\",\"_id\":\"").append(id).append("\"}}\n");
            bulk.append(toJson(hit.get("_source"))).append('\n');
            copied++;
        }
        HttpHeaders headers = headers(ds, secret);
        headers.setContentType(org.springframework.http.MediaType.valueOf("application/x-ndjson"));
        ResponseEntity<String> response = restTemplate.exchange(baseUrl(ds) + "/_bulk", HttpMethod.POST,
                new HttpEntity<>(bulk.toString(), headers), String.class);
        if (response.getBody() != null && response.getBody().contains("\"errors\":true")) {
            throw new IllegalStateException("ES _bulk 部分失败: " + response.getBody());
        }
        return copied;
    }

    private Map<String, Object> postJsonForMap(String url, HttpHeaders headers, Object body) {
        ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
        return response.getBody() == null ? new LinkedHashMap<>() : response.getBody();
    }

    private String toJson(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("ES 文档序列化失败", e);
        }
    }

    @Override
    public Map<String, String> describeCapabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        caps.put("keySpace", "index");
        caps.put("fingerprint", "docCount + ordered _id hash (first N)");
        caps.put("sampling", "_search size=1000, union of mapping properties");
        caps.put("ddl", "PUT /{index} with mappings");
        caps.put("transaction", "none (near-real-time refresh)");
        return caps;
    }

    @Override
    public String getSupportedLevel() {
        return "L2";
    }
}
