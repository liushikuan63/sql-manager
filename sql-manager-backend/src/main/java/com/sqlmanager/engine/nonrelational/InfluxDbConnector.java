package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * InfluxDB 2.x 非关系型连接器（HTTP /api/v2 协议）。
 *
 * <p>键空间 = bucket + measurement；指纹 = 时间范围首末点 + series 数量；抽样 = SHOW FIELD KEYS 的字段类型并集。</p>
 */
public class InfluxDbConnector extends AbstractNonRelationalConnector {

    @Override
    public String getDbType() {
        return "INFLUXDB";
    }

    private HttpHeaders headers(DataSource ds, String secret) {
        HttpHeaders headers = jsonHeaders();
        // InfluxDB 2.x 用 token；把 username 字段复用为 org，secret 为 token。
        String token = secret == null ? "" : secret;
        if (token.isEmpty() && ds.getUsername() != null) {
            token = ds.getUsername();
        }
        headers.set("Authorization", "Token " + token);
        return headers;
    }

    private String org(DataSource ds) {
        return ds.getUsername() == null || ds.getUsername().isEmpty() ? "test" : ds.getUsername();
    }

    @Override
    public Map<String, String> testConnection(DataSource ds, String secret) {
        Map<String, Object> health = getJson(baseUrl(ds) + "/health", jsonHeaders());
        Map<String, String> result = new LinkedHashMap<>();
        result.put("product", "InfluxDB");
        result.put("version", String.valueOf(health.get("version")));
        result.put("protocol", "http-v2");
        return result;
    }

    @Override
    public List<String> listSchemas(DataSource ds, String secret) {
        List<String> buckets = new ArrayList<>();
        Map<String, Object> response = getJson(baseUrl(ds) + "/api/v2/buckets?limit=100", headers(ds, secret));
        List<Map<String, Object>> items = (List<Map<String, Object>>) response.get("buckets");
        if (items != null) {
            for (Map<String, Object> bucket : items) {
                buckets.add(String.valueOf(bucket.get("name")));
            }
        }
        return buckets;
    }

    @Override
    public List<Map<String, Object>> listTables(DataSource ds, String secret, String schema) {
        List<Map<String, Object>> tables = new ArrayList<>();
        String bucket = schema == null || schema.isEmpty() ? defaultBucket(ds) : schema;
        String query = "SHOW MEASUREMENTS";
        List<String> measurements = queryFirstColumn(ds, secret, bucket, query, "name");
        for (String measurement : measurements) {
            tables.add(table(measurement, "measurement", null));
        }
        return tables;
    }

    @Override
    public List<Map<String, Object>> listColumns(DataSource ds, String secret, String schema, String table) {
        List<Map<String, Object>> columns = new ArrayList<>();
        String bucket = schema == null || schema.isEmpty() ? defaultBucket(ds) : schema;
        String query = "SHOW FIELD KEYS FROM \"" + table + "\"";
        Map<String, Object> response = queryInflux(ds, secret, bucket, query);
        List<Map<String, Object>> series = (List<Map<String, Object>>) response.get("results");
        if (series != null) {
            for (Map<String, Object> result : series) {
                List<Map<String, Object>> rows = (List<Map<String, Object>>) result.get("series");
                if (rows == null) continue;
                for (Map<String, Object> s : rows) {
                    List<List<Object>> values = (List<List<Object>>) s.get("values");
                    if (values == null) continue;
                    for (List<Object> row : values) {
                        String field = String.valueOf(row.get(0));
                        String type = String.valueOf(row.get(1));
                        columns.add(column(field, type, "time".equals(field), true));
                    }
                }
            }
        }
        // _time 与 _measurement 为 InfluxDB 内置列。
        columns.add(0, column("_time", "timestamp", true, false));
        columns.add(column("_measurement", "string", false, false));
        return columns;
    }

    private String enc(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 编码不可用", e);
        }
    }

    private String defaultBucket(DataSource ds) {
        return ds.getDbName() == null || ds.getDbName().isEmpty() ? "dbx" : ds.getDbName();
    }

    private Map<String, Object> queryInflux(DataSource ds, String secret, String bucket, String sql) {
        // InfluxQL 的 /query 用表单提交（q=...），避免 URL 编码把空格转成 '+' 导致解析失败。
        org.springframework.util.LinkedMultiValueMap<String, String> form =
                new org.springframework.util.LinkedMultiValueMap<>();
        form.add("q", sql);
        form.add("db", bucket);
        HttpHeaders headers = headers(ds, secret);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED);
        ResponseEntity<Map> response = restTemplate.exchange(
                baseUrl(ds) + "/query", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class);
        return response.getBody() == null ? new LinkedHashMap<>() : response.getBody();
    }

    private List<String> queryFirstColumn(DataSource ds, String secret, String bucket, String sql, String column) {
        List<String> values = new ArrayList<>();
        Map<String, Object> response = queryInflux(ds, secret, bucket, sql);
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        if (results == null) return values;
        for (Map<String, Object> result : results) {
            List<Map<String, Object>> series = (List<Map<String, Object>>) result.get("series");
            if (series == null) continue;
            for (Map<String, Object> s : series) {
                List<List<Object>> rows = (List<List<Object>>) s.get("values");
                if (rows == null) continue;
                for (List<Object> row : rows) {
                    values.add(String.valueOf(row.get(0)));
                }
            }
        }
        return values;
    }

    @Override
    public String generateDdl(TableMeta table) {
        return "CREATE MEASUREMENT \"" + table.getTableName() + "\""
                + " -- InfluxDB 2.x 无显式建表，写入首个 point 即创建 measurement";
    }

    @Override
    public int copyData(DataSource ds, String secret, String schema, String sourceTable, String targetTable) {
        String bucket = schema == null || schema.isEmpty() ? defaultBucket(ds) : schema;
        String sql = "SELECT * FROM \"" + sourceTable + "\"";
        Map<String, Object> response = queryInflux(ds, secret, bucket, sql);
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        int copied = 0;
        if (results == null) return 0;
        StringBuilder lines = new StringBuilder();
        for (Map<String, Object> result : results) {
            List<Map<String, Object>> series = (List<Map<String, Object>>) result.get("series");
            if (series == null) continue;
            for (Map<String, Object> s : series) {
                List<String> columns = (List<String>) s.get("columns");
                List<List<Object>> values = (List<List<Object>>) s.get("values");
                if (columns == null || values == null) continue;
                for (List<Object> row : values) {
                    StringBuilder line = new StringBuilder(targetTable);
                    StringBuilder fields = new StringBuilder();
                    for (int i = 0; i < columns.size(); i++) {
                        String col = columns.get(i);
                        Object value = row.get(i);
                        if ("time".equals(col)) continue;
                        if (fields.length() > 0) fields.append(',');
                        fields.append(col).append('=').append(formatField(value));
                    }
                    if (fields.length() == 0) continue;
                    line.append(' ').append(fields);
                    Object time = row.get(columns.indexOf("time"));
                    line.append(' ').append(toEpochNanos(time));
                    lines.append(line).append('\n');
                    copied++;
                }
            }
        }
        if (copied > 0) {
            HttpHeaders headers = headers(ds, secret);
            headers.setContentType(org.springframework.http.MediaType.TEXT_PLAIN);
            String url = baseUrl(ds) + "/api/v2/write?bucket=" + enc(bucket)
                    + "&org=" + enc(org(ds)) + "&precision=ns";
            restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(lines.toString(), headers), String.class);
        }
        return copied;
    }

    private String formatField(Object value) {
        if (value == null) return "\"\"";
        if (value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        return "\"" + String.valueOf(value).replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private long toEpochNanos(Object time) {
        if (time instanceof Number) return ((Number) time).longValue();
        try {
            java.time.Instant instant = java.time.Instant.parse(String.valueOf(time));
            return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
        } catch (Exception e) {
            return System.currentTimeMillis() * 1_000_000L;
        }
    }

    @Override
    public Map<String, String> describeCapabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        caps.put("keySpace", "bucket + measurement + tag set");
        caps.put("fingerprint", "first/last timestamp + series cardinality");
        caps.put("sampling", "SHOW FIELD KEYS union + first N points");
        caps.put("ddl", "implicit on first write; explicit bucket creation");
        caps.put("transaction", "none; last-write-wins on identical timestamp+tags");
        return caps;
    }

    @Override
    public String getSupportedLevel() {
        return "L1";
    }
}
