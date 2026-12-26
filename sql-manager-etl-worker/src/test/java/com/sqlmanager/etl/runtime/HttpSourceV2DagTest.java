package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.http.HttpSourceV2Executor;
import com.sqlmanager.etl.connector.jdbc.RecordSource;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HttpSourceV2DagTest {
    private static final String ORIGIN = "https://api.example.test/";
    private static final String REF = "secret://demo";

    private static ObjectNode snapshot() {
        ObjectNode snapshot = MultiSinkDagTest.snapshot(2).put("capabilityVersion", "file-dag-v7");
        ObjectNode node = ((ObjectNode) snapshot.at("/definition/nodes/0")).put("kind", "HTTP_SOURCE");
        ObjectNode config = (ObjectNode) node.path("config");
        config.remove("assetId");
        config.put("url", ORIGIN + "rows").put("maxBytes", 4096).put("maxPages", 4)
                .put("method", "POST").put("requestBody", "{\"active\":true}").put("recordsPath", "$.result.rows")
                .put("paginationMode", "OFFSET").put("pageSize", 2).put("authType", "API_KEY").put("secretRef", REF);
        ObjectNode source = ((ObjectNode) snapshot.at("/plan/sources/0")).removeAll();
        source.setAll(config.deepCopy());
        source.put("kind", "HTTP_SOURCE").put("nodeId", "read_a").put("origin", ORIGIN)
                .put("policyId", "http-public-v1").put("policyHash", "a".repeat(64));
        snapshot.at("/plan/sinks").forEach(sink -> ((ObjectNode) sink).put("kind", "JDBC_SINK"));
        return snapshot;
    }

    @Test void fullDagBindsPostAndCorrectOffsetDefaults() throws Exception {
        HttpSourcePlan plan = FileDagSnapshotPlan.parse(snapshot()).allSources.get("read_a").httpPlan;
        assertTrue(plan.usesV2());
        assertEquals(0, plan.startPage);
        assertEquals("offset", plan.pageParam);
        assertEquals("limit", plan.sizeParam);
        assertEquals("$.result.rows", plan.recordsPath);
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> fail("no network"));
        Exception missing = assertThrows(IllegalArgumentException.class, () ->
                plan.source(policy, StatefulChainSupport.HOOKS, System.nanoTime(), 20, 1024, 20, Map.of()));
        assertEquals("HTTP_SOURCE_SECRET_MISSING", missing.getMessage());
    }

    @ParameterizedTest @ValueSource(strings = {"method", "requestBody", "paginationMode", "pageSize", "recordsPath", "secretRef", "authType"})
    void frozenOptionsMustMatchConfiguration(String key) {
        ObjectNode snapshot = snapshot();
        ((ObjectNode) snapshot.at("/plan/sources/0")).remove(key);
        assertThrows(IOException.class, () -> HttpSourcePlan.parse(snapshot.at("/plan/sources/0"),
                snapshot.at("/definition/nodes/0"), "file-dag-v7"));
    }

    @ParameterizedTest @ValueSource(strings = {"{\"authType\":\"API_KEY_QUERY\"}", "{\"authHeader\":\"query:k\"}",
            "{\"requestBody\":\"{\\\"token\\\":\\\"fixture\\\"}\"}", "{\"requestBody\":\"{}{}\"}", "{\"requestBody\":\"invalid\"}",
            "{\"method\":\"GET\"}", "{\"format\":\"CSV\"}", "{\"paginationMode\":\"CURSOR\"}", "{\"pageSize\":0}",
            "{\"retry\":{\"policyId\":\"http-status-retry-v1\",\"maxRetries\":0}}"})
    void matchingButUnsupportedOptionsCannotReachNetwork(String extras) throws Exception {
        ObjectNode snapshot = snapshot();
        ObjectNode change = WorkerJson.parse(extras.getBytes(StandardCharsets.UTF_8));
        ((ObjectNode) snapshot.at("/plan/sources/0")).setAll(change);
        ((ObjectNode) snapshot.at("/definition/nodes/0/config")).setAll(change);
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"$"})
    void cursorRejectsRootArraysEvenWhenThePlanMatchesTheDefinition(String recordsPath) throws Exception {
        ObjectNode snapshot = snapshot();
        ObjectNode config = (ObjectNode) snapshot.at("/definition/nodes/0/config");
        ObjectNode source = (ObjectNode) snapshot.at("/plan/sources/0");
        for (ObjectNode options : List.of(config, source)) {
            options.remove("pageSize");
            if (recordsPath == null) options.remove("recordsPath");
            else options.put("recordsPath", recordsPath);
        }
        assertNotNull(FileDagSnapshotPlan.parse(snapshot));
        for (ObjectNode options : List.of(config, source)) {
            options.put("paginationMode", "cursor").put("nextCursorPath", "meta.next");
        }
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
        for (ObjectNode options : List.of(config, source)) options.put("recordsPath", "data.items");
        HttpSourcePlan plan = FileDagSnapshotPlan.parse(snapshot).allSources.get("read_a").httpPlan;
        assertEquals("data.items", plan.recordsPath);
        assertEquals("meta.next", plan.nextCursorPath);
    }

    @Test void oauthRequiresAnAuthorizedIssuerAndTheExactFrozenUrl() throws Exception {
        ObjectNode snapshot = snapshot();
        String issuer = "https://auth.example.test/";
        ObjectNode bootstrap = WorkerJson.JSON.createObjectNode().put("policyId", "http-public-v1");
        var allowed = bootstrap.putArray("allowedOrigins").add(ORIGIN);
        ObjectNode plan = (ObjectNode) snapshot.at("/plan/sources/0");
        ObjectNode config = (ObjectNode) snapshot.at("/definition/nodes/0/config");
        for (ObjectNode source : List.of(config, plan)) source.put("authType", "OAUTH2").put("oauthTokenUrl", issuer + "token");
        String hash = WorkerJson.snapshotHash(allowed);
        plan.put("policyHash", hash);
        bootstrap.put("policyHash", hash);
        HttpSourcePlan first = FileDagSnapshotPlan.parse(snapshot).allSources.get("read_a").httpPlan;
        assertThrows(IOException.class, () -> first.policy(bootstrap));
        hash = WorkerJson.snapshotHash(allowed.add(issuer));
        plan.put("policyHash", hash);
        bootstrap.put("policyHash", hash);
        assertNotNull(FileDagSnapshotPlan.parse(snapshot).allSources.get("read_a").httpPlan.policy(bootstrap));
        config.put("oauthTokenUrl", ORIGIN + "other");
        assertThrows(IOException.class, () -> FileDagSnapshotPlan.parse(snapshot));
    }

    @Test void offsetPostUsesHeaderOnly() throws Exception {
        List<String> observed = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rows", exchange -> {
            String payload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            boolean header = "fixture".equals(exchange.getRequestHeaders().getFirst("X-API-Key"));
            observed.add(exchange.getRequestMethod() + " " + query + " " + payload + " " + header);
            String rows = observed.size() == 1 ? "[{\"id\":1},{\"id\":2}]" : "[{\"id\":3}]";
            byte[] bytes = ("{\"result\":{\"rows\":" + rows + "}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/rows", "POST", Map.of(), "{\"active\":true}",
                    HttpSourceV2Executor.AuthType.API_KEY, "fixture", null, null, "X-API-Key", "HEADER",
                    HttpSourceV2Executor.PaginationMode.OFFSET, null, null, 0, 2, null, null, 4, "$.result.rows", 10);
            var rows = new HttpSourceV2Executor().fetchAll(spec);
            assertEquals(List.of(1, 2, 3), rows.stream().map(row -> row.get("id")).toList());
            assertEquals(List.of("POST offset=0&limit=2 {\"active\":true} true", "POST offset=2&limit=2 {\"active\":true} true"), observed);
        } finally {
            server.stop(0);
        }
    }

    @Test void queryAuthenticationIsRejectedBeforeDispatchAndNeverPrinted() {
        HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                "http://127.0.0.1:1/rows", "GET", Map.of(), null,
                HttpSourceV2Executor.AuthType.API_KEY, "fixture", null, null, "key", "QUERY",
                HttpSourceV2Executor.PaginationMode.NONE, null, null, 1, 0, null, null, 1, "$", 10);
        IOException error = assertThrows(IOException.class, () -> new HttpSourceV2Executor().fetchAll(spec));
        assertEquals("HTTP_SOURCE_AUTH_LOCATION_UNSUPPORTED", error.getMessage());
        assertFalse(spec.toString().contains("fixture"));
    }

    @Test void repeatedCursorsAreRejectedEvenOnEmptyPages() throws Exception {
        List<String> queries = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/items", exchange -> {
            queries.add(exchange.getRequestURI().getRawQuery());
            byte[] bytes = "{\"data\":[],\"meta\":{\"next\":\"a+b/c\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/items?include=active", "GET", Map.of(), null,
                    HttpSourceV2Executor.AuthType.NONE, null, null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.CURSOR, null, null, 0, 0, "after", "meta.next", 4, "data", 10);
            IOException error = assertThrows(IOException.class, () -> new HttpSourceV2Executor().fetchAll(spec));
            assertEquals("HTTP_PAGE_CYCLE", error.getMessage());
            assertEquals(List.of("include=active", "include=active&after=a%2Bb%2Fc"), queries);
        } finally {
            server.stop(0);
        }
    }

    @Test void typedResponsesShareRowByteAndDeadlineBudgets() throws Exception {
        HttpSourcePlan plan = FileDagSnapshotPlan.parse(snapshot()).allSources.get("read_a").httpPlan;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String firstPage = "{\"rows\":[{\"id\":9223372036854775807},{\"id\":2}]}";
        String lastPage = "{\"rows\":[{\"id\":3}]}";
        server.createContext("/items", exchange -> {
            boolean first = exchange.getRequestURI().getQuery().startsWith("offset=0");
            byte[] bytes = (first ? firstPage : lastPage).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/items", "GET", Map.of(), null,
                    HttpSourceV2Executor.AuthType.NONE, null, null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.OFFSET, null, null, 0, 2, null, null, 3, "rows", 10);
            var executor = new HttpSourceV2Executor();
            List<Object> ids = new ArrayList<>();
            int bytes = firstPage.length() + lastPage.length();
            var limits = RecordFileLimits.defaults();
            executor.read(spec, null, plan.schema, limits, bytes, Long.MAX_VALUE,
                    StatefulChainSupport.HOOKS, row -> ids.add(row.get("id")));
            assertEquals(List.of(Long.MAX_VALUE, 2L, 3L), ids);
            var twoRows = new RecordFileLimits(limits.maxBytes(), 2, limits.maxFieldBytes(), limits.maxRecordBytes());
            assertThrows(RecordSource.LimitExceeded.class, () -> executor.read(spec, null, plan.schema, twoRows,
                    bytes, Long.MAX_VALUE, StatefulChainSupport.HOOKS, row -> {}));
            IOException exceeded = assertThrows(IOException.class, () -> executor.read(spec, null, plan.schema, limits,
                    bytes - 1, Long.MAX_VALUE, StatefulChainSupport.HOOKS, row -> {}));
            assertEquals("HTTP_BODY_LIMIT", exceeded.getMessage());
            IOException expired = assertThrows(IOException.class, () -> executor.read(spec, null, plan.schema, limits,
                    bytes, System.nanoTime() - 1, StatefulChainSupport.HOOKS, row -> fail()));
            assertEquals("HTTP_DEADLINE", expired.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"{}", "{\"rows\":null}", "{\"rows\":[1]}", "{\"rows\":{}}", "{\"rows\":[]}{}"})
    void invalidRecordPathOrMalformedDataCannotSucceedAsEmpty(String document) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/items", exchange -> {
            byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/items", "GET", Map.of(), null,
                    HttpSourceV2Executor.AuthType.NONE, null, null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.NONE, null, null, 1, 0, null, null, 1, "rows", 10);
            assertThrows(IOException.class, () -> new HttpSourceV2Executor().fetchAll(spec));
        } finally {
            server.stop(0);
        }
    }
}
