package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.entity.DataSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 非关系型连接器公共基类：统一 host/port/超时/认证头处理。
 */
public abstract class AbstractNonRelationalConnector implements NonRelationalConnector {

    protected static final int CONNECT_TIMEOUT_MS = 8000;
    protected static final int READ_TIMEOUT_MS = 20000;

    protected final RestTemplate restTemplate;

    protected AbstractNonRelationalConnector() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        this.restTemplate = new RestTemplate(factory);
    }

    protected String baseUrl(DataSource ds) {
        String scheme = Boolean.TRUE.equals(readBoolean(ds, "https")) ? "https" : "http";
        return scheme + "://" + ds.getHost() + ":" + ds.getPort();
    }

    private Boolean readBoolean(DataSource ds, String key) {
        // DataSource 没有额外属性字段，保留扩展点；默认 http。
        return Boolean.FALSE;
    }

    protected HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(java.util.Collections.singletonList(MediaType.APPLICATION_JSON));
        return headers;
    }

    protected HttpHeaders basicAuthHeaders(DataSource ds, String secret) {
        HttpHeaders headers = jsonHeaders();
        if (ds.getUsername() != null && !ds.getUsername().isEmpty()) {
            String token = ds.getUsername() + ":" + (secret == null ? "" : secret);
            headers.set("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString(token.getBytes(StandardCharsets.UTF_8)));
        }
        return headers;
    }

    protected Map<String, Object> getJson(String url, HttpHeaders headers) {
        ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        return response.getBody() == null ? new LinkedHashMap<>() : response.getBody();
    }

    protected String getRaw(String url, HttpHeaders headers) {
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        return response.getBody();
    }

    protected void putJson(String url, HttpHeaders headers, Object body) {
        restTemplate.exchange(url, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    protected void postJson(String url, HttpHeaders headers, Object body) {
        restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    protected static Map<String, Object> column(String name, String type, boolean primaryKey, boolean nullable) {
        Map<String, Object> col = new LinkedHashMap<>();
        col.put("name", name);
        col.put("type", type);
        col.put("primaryKey", primaryKey);
        col.put("nullable", nullable);
        col.put("columnName", name);
        col.put("originalTypeName", type);
        return col;
    }

    protected static Map<String, Object> table(String name, String type, String comment) {
        Map<String, Object> tbl = new LinkedHashMap<>();
        tbl.put("name", name);
        tbl.put("tableName", name);
        tbl.put("type", type);
        tbl.put("remarks", comment == null ? "" : comment);
        return tbl;
    }
}
