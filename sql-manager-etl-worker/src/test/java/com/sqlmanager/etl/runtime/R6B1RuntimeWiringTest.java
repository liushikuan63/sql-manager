package com.sqlmanager.etl.runtime;

import com.sqlmanager.etl.connector.http.HttpSourceV2Executor;
import com.sqlmanager.etl.connector.jdbc.DynamicJdbcDriverLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R6B1RuntimeWiringTest {

    @Test
    void dynamicJdbcDriverLoaderLoadsValidJarAndRejectsTamperedSha(@TempDir Path tempDir) throws Exception {
        Path jar = buildMockDriverJar(tempDir);
        String validSha = DynamicJdbcDriverLoader.computeSha256(jar);

        try {
            Driver loaded = DynamicJdbcDriverLoader.loadDriver(jar.toString(), "mock.ext.TestExternalDriver", validSha);
            assertNotNull(loaded);
            assertTrue(loaded.acceptsURL("jdbc:mockext://localhost:1234/db"));

            // Negative: tampered SHA-256 must be rejected with ETL_DRIVER_UNTRUSTED
            String tamperedSha = "0".repeat(64);
            SecurityException shaEx = assertThrows(SecurityException.class, () ->
                    DynamicJdbcDriverLoader.loadDriver(jar.toString(), "mock.ext.TestExternalDriver", tamperedSha));
            assertTrue(shaEx.getMessage().contains("ETL_DRIVER_UNTRUSTED"));

            // Negative: invalid class name rejected
            SecurityException clsEx = assertThrows(SecurityException.class, () ->
                    DynamicJdbcDriverLoader.loadDriver(jar.toString(), "bad class name;", validSha));
            assertTrue(clsEx.getMessage().contains("ETL_DRIVER_UNTRUSTED"));
        } finally {
            DynamicJdbcDriverLoader.clearCache();
        }
    }

    @Test
    void httpSourceV2SupportsOAuth2AndCursorPaginationAndBlocks302Redirect() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/oauth/token", ex -> {
            byte[] resp = "{\"access_token\":\"tok-r6b1\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        server.createContext("/api/items", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer tok-r6b1".equals(auth)) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            String query = ex.getRequestURI().getQuery();
            String body;
            if (query == null || !query.contains("cursor=")) {
                body = "{\"data\":[{\"id\":1}],\"next\":\"c2\"}";
            } else if (query.contains("cursor=c2")) {
                body = "{\"data\":[{\"id\":2}],\"next\":\"c3\"}";
            } else {
                body = "{\"data\":[{\"id\":3}],\"next\":null}";
            }
            byte[] resp = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        server.createContext("/api/redirect", ex -> {
            ex.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data/");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            HttpSourceV2Executor exec = new HttpSourceV2Executor();
            HttpSourceV2Executor.RequestSpec spec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + port + "/api/items",
                    "GET", Map.of(), null,
                    HttpSourceV2Executor.AuthType.OAUTH2, "cid:csec", null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.CURSOR, "page", "size", 1, 1,
                    "cursor", "$.next", 10, "$.data", 10,
                    "http://127.0.0.1:" + port + "/oauth/token");
            List<Map<String, Object>> rows = exec.fetchAll(spec);
            assertEquals(3, rows.size());
            assertEquals(1, ((Number) rows.get(0).get("id")).intValue());
            assertEquals(3, ((Number) rows.get(2).get("id")).intValue());

            // Negative: 302 redirect must not be followed
            HttpSourceV2Executor.RequestSpec redirectSpec = new HttpSourceV2Executor.RequestSpec(
                    "http://127.0.0.1:" + port + "/api/redirect",
                    "GET", Map.of(), null,
                    HttpSourceV2Executor.AuthType.NONE, null, null, null, null, null,
                    HttpSourceV2Executor.PaginationMode.NONE, null, null, 1, 0,
                    null, null, 1, "$", 10, null);
            IOException redirectEx = assertThrows(IOException.class, () -> exec.fetchAll(redirectSpec));
            assertTrue(redirectEx.getMessage().contains("HTTP_SOURCE_STATUS_302"));
        } finally {
            server.stop(0);
        }
    }

    private static Path buildMockDriverJar(Path dir) throws Exception {
        Path srcDir = dir.resolve("src/mock/ext");
        Files.createDirectories(srcDir);
        Path javaFile = srcDir.resolve("TestExternalDriver.java");
        String code = """
                package mock.ext;
                import java.sql.*;
                import java.util.Properties;
                import java.util.logging.Logger;
                public class TestExternalDriver implements Driver {
                    public Connection connect(String url, Properties info) { return null; }
                    public boolean acceptsURL(String url) { return url != null && url.startsWith("jdbc:mockext:"); }
                    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
                    public int getMajorVersion() { return 1; }
                    public int getMinorVersion() { return 0; }
                    public boolean jdbcCompliant() { return false; }
                    public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
                }
                """;
        Files.writeString(javaFile, code, StandardCharsets.UTF_8);
        Path outDir = dir.resolve("classes");
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK compiler required");
        int rc = compiler.run(null, null, null, "-d", outDir.toString(), javaFile.toString());
        assertEquals(0, rc);

        Path jar = dir.resolve("mock-ext-driver.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
            Path classFile = outDir.resolve("mock/ext/TestExternalDriver.class");
            jos.putNextEntry(new JarEntry("mock/ext/TestExternalDriver.class"));
            jos.write(Files.readAllBytes(classFile));
            jos.closeEntry();
        }
        return jar;
    }
}
