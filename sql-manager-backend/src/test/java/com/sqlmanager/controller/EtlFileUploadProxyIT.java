package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Explicit -Dtest=EtlFileUploadProxyIT only. The caller provisions an isolated, disposable
 * application, empty file root and front proxy. No database access or asset publication here.
 * Only the four newly created file pairs are retained for the caller's restart/disk checks.
 */
class EtlFileUploadProxyIT {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String FILES = "/etl/files";
    private static final String BINARY = "application/octet-stream";
    private static final int MIB = 1024 * 1024;
    private static final int LIMIT = 64 * MIB;
    private static final int BLOCK = 64 * 1024;
    private String base;
    private String fixture;
    private String bearer;
    private long actor;
    private String storage;

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void rawUploadsThroughDisposableProxy() throws Exception {
        Map<String, String> env = System.getenv();
        base = endpoint(env);
        fixture = env.get("DF28_UPLOAD_FIXTURE");
        get("/health/ready", null).ready();
        login(env);
        get("/__missing_upload_" + UUID.randomUUID(), null).missingRoute();

        // Send the actual extra byte, not just an oversized length header. With chunked HTTP
        // the proxy can only reject when the sum of received chunk sizes exceeds its limit.
        String over = freshKey();
        upload(over, LIMIT + 1, LIMIT + 1, BINARY, Mode.CHUNKED).rejected(413, "dfDeploy.proxyTooLarge");
        absent(over);
        System.out.println("status=proxy-413 sizeBytes=" + (LIMIT + 1));
        String invalid = freshKey();
        upload(invalid, LIMIT + 1, 1, BINARY, Mode.FIXED).rejected(413, "etl.error.ETL_FILE_SIZE_INVALID");
        absent(invalid);
        String wrongType = freshKey();
        assertEquals(415, upload(wrongType, 256, 256, "text/plain", Mode.FIXED).status);
        absent(wrongType);
        String partial = freshKey();
        upload(partial, MIB, MIB / 2, BINARY, Mode.FIXED).rejected(422, "etl.error.ETL_FILE_SIZE_MISMATCH");
        absent(partial);
        // Unlike the length guard, a wrong digest exercises cleanup after a full write.
        String damaged = freshKey();
        upload(damaged, MIB, MIB, BINARY, Mode.BAD_DIGEST).rejected(422, "etl.error.ETL_FILE_DIGEST_MISMATCH");
        absent(damaged);
        System.out.println("status=digest-422 sizeBytes=" + MIB);
        String cancelled = freshKey();
        cancelHalfway(cancelled);
        absent(cancelled);
        System.out.println("status=application-413,wrong-type-415,partial-422,cancelled-unpublished");

        String first = freshKey();
        JsonNode original = accepted(first, MIB, Mode.FIXED);
        JsonNode replay = upload(first, MIB, MIB, BINARY, Mode.FIXED).success(201);
        assertTrue(original.equals(replay), "retry returned different metadata");
        upload(first, MIB + 1, MIB + 1, BINARY, Mode.FIXED).rejected(409, "etl.error.ETL_FILE_ID_CONFLICT");
        verifyReads(first, original);
        System.out.println("status=retry-201,conflict-409");
        accepted(freshKey(), MIB + 1, Mode.FIXED);
        accepted(freshKey(), LIMIT, Mode.FIXED);
        accepted(freshKey(), MIB + 2, Mode.SLOW);
        // Check again after the slow operation, not just in the cancellation race window.
        for (String key : new String[]{over, invalid, wrongType, partial, damaged, cancelled}) absent(key);
        get("/health/ready", null).ready();
        System.out.println("status=ready-and-rejected-uploads-absent");
    }

    static String endpoint(Map<String, String> env) {
        String port = env.get("DF28_UPLOAD_PORT");
        String fixture = env.get("DF28_UPLOAD_FIXTURE");
        String user = env.get("DF28_UPLOAD_USER");
        String secret = env.get("DF28_UPLOAD_PASSWORD");
        if (port == null || !port.matches("[1-9][0-9]{4}") || Integer.parseInt(port) > 65535
                || fixture == null || !fixture.matches("df28-[A-Za-z0-9_.-]{1,79}")
                || user == null || user.trim().isEmpty() || !user.trim().equals(user) || user.length() > 64
                || secret == null || secret.trim().isEmpty() || secret.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("disposable DF28_UPLOAD_PORT/FIXTURE/USER/PASSWORD required");
        }
        return "http://127.0.0.1:" + port + "/sql-manager/api";
    }

    private void login(Map<String, String> env) throws Exception {
        String user = env.get("DF28_UPLOAD_USER");
        byte[] request = JSON.writeValueAsBytes(JSON.createObjectNode().put("username", user)
                .put("password", env.get("DF28_UPLOAD_PASSWORD")));
        HttpURLConnection connection = open("/auth/login", null);
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(request.length);
            try (OutputStream output = connection.getOutputStream()) { output.write(request); }
            JsonNode login = read(connection).success(200);
            assertTrue(user.equals(login.path("username").textValue()) && "ADMIN".equals(login.path("role").textValue()),
                    "isolated administrator required");
            JsonNode id = login.path("userId");
            assertTrue(id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0, "administrator id");
            actor = id.longValue();
            bearer = login.path("token").textValue();
            assertTrue(bearer != null && bearer.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"), "login token");
        } finally {
            connection.disconnect();
        }
        JsonNode identity = get("/auth/userinfo", null).success(200);
        JsonNode authenticatedId = identity.path("userId");
        assertTrue(authenticatedId.isIntegralNumber() && authenticatedId.canConvertToLong()
                && authenticatedId.longValue() == actor && user.equals(identity.path("username").textValue())
                && "ADMIN".equals(identity.path("role").textValue()), "session identity");
        // ci-upload-files.py binds each ETF1 owner to this verified, disposable fixture account.
        System.out.println("status=authenticated-actor actorId=" + actor);
    }

    private String freshKey() throws Exception {
        String key = fixture + ":" + UUID.randomUUID();
        absent(key);
        return key;
    }

    private void absent(String key) throws Exception {
        get(FILES + "/upload", key).rejected(404, "etl.error.ETL_FILE_NOT_FOUND");
    }

    private JsonNode accepted(String key, int size, Mode mode) throws Exception {
        JsonNode data = upload(key, size, size, BINARY, mode).success(201);
        String id = assetId(actor, key);
        String hash = sha256(size);
        assertTrue(id.equals(data.path("assetId").textValue()), "unexpected asset id");
        assertTrue(data.path("sizeBytes").isIntegralNumber() && data.path("sizeBytes").canConvertToInt()
                && data.path("sizeBytes").intValue() == size, "file size");
        assertTrue(hash.equals(data.path("sha256").textValue()), "file digest");
        String root = data.path("storageIdentity").textValue();
        assertTrue(data.size() == 4 && root != null && root.matches("[0-9a-f]{64}"), "public metadata shape");
        if (storage == null) storage = root;
        assertTrue(storage.equals(root), "file store changed between uploads");
        verifyReads(key, data);
        System.out.println("status=" + mode + "-201 sizeBytes=" + size + " assetId=" + id + " sha256=" + hash);
        return data;
    }

    private void verifyReads(String key, JsonNode expected) throws Exception {
        assertTrue(expected.equals(get(FILES + "/upload", key).success(200)), "metadata by key");
        // Never follow an arbitrary server-supplied identifier to another object.
        assertTrue(expected.equals(get(FILES + "/" + assetId(actor, key), null).success(200)), "metadata by id");
    }

    private enum Mode { FIXED, CHUNKED, SLOW, BAD_DIGEST }

    private HttpURLConnection binaryPost(String key, int declared, String type) throws Exception {
        HttpURLConnection connection = open(FILES, key);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", type);
        connection.setRequestProperty("X-File-Size", Integer.toString(declared));
        connection.setRequestProperty("X-File-SHA256", sha256(declared));
        return connection;
    }

    private Reply upload(String key, int declared, int actual, String type, Mode mode) throws Exception {
        HttpURLConnection connection = binaryPost(key, declared, type);
        try {
            if (mode == Mode.BAD_DIGEST) connection.setRequestProperty("X-File-SHA256", sha256(actual - 1));
            if (mode == Mode.CHUNKED || mode == Mode.SLOW) connection.setChunkedStreamingMode(BLOCK);
            else connection.setFixedLengthStreamingMode(actual);
            try (OutputStream output = connection.getOutputStream()) {
                writePayload(output, actual, mode == Mode.SLOW);
            }
            return read(connection);
        } finally {
            connection.disconnect();
        }
    }

    private void cancelHalfway(String key) throws Exception {
        HttpURLConnection connection = binaryPost(key, MIB, BINARY);
        try {
            connection.setFixedLengthStreamingMode(MIB);
            OutputStream output = connection.getOutputStream();
            writePayload(output, MIB / 2, false);
            output.flush();
            // Abort the socket, not a successful end-of-body or a fabricated 422 response.
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String path, String key) throws Exception {
        URL url = new URL(base + path);
        ProxySelector selector = ProxySelector.getDefault();
        if (selector != null) {
            for (Proxy proxy : selector.select(url.toURI())) {
                assertTrue(proxy.type() == Proxy.Type.DIRECT, "local fixture must not use an external proxy");
            }
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(165000);
        connection.setRequestProperty("Accept", "application/json");
        if (bearer != null) connection.setRequestProperty("Authorization", "Bearer " + bearer);
        if (key != null) connection.setRequestProperty("Idempotency-Key", key);
        return connection;
    }

    private Reply get(String path, String key) throws Exception {
        HttpURLConnection connection = open(path, key);
        try { return read(connection); }
        finally { connection.disconnect(); }
    }

    private static Reply read(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while (input != null && (n = input.read(buffer)) != -1) {
                assertTrue(bytes.size() + n <= BLOCK, "unexpectedly large response");
                bytes.write(buffer, 0, n);
            }
        }
        return new Reply(status, connection.getContentType(), bytes.toByteArray());
    }

    static final class Reply {
        final int status;
        final JsonNode body;

        Reply(int status, String type, byte[] bytes) {
            this.status = status;
            try {
                body = type != null && "application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())
                        ? JSON.readTree(bytes) : JSON.nullNode();
            } catch (IOException invalid) {
                // A Jackson diagnostic may contain the authentication response. Never report it.
                throw new AssertionError("invalid JSON, status=" + status);
            }
        }

        private void envelope(int http, int code) {
            assertEquals(http, status, "HTTP status");
            assertTrue(body.isObject() && body.path("code").isInt() && body.path("code").intValue() == code,
                    "unexpected application code, status=" + status);
        }

        JsonNode success(int http) {
            envelope(http, 0);
            assertTrue(body.path("data").isObject(), "missing result data");
            return body.path("data");
        }

        void missingRoute() {
            // Spring's container can emit either an HTML or a JSON 404; an SPA 200 is never valid.
            assertEquals(404, status, "authenticated missing API");
            if (body.isNull()) return;
            boolean code404 = body.path("code").isInt() && body.path("code").intValue() == 404;
            boolean status404 = body.path("status").isInt() && body.path("status").intValue() == 404;
            assertTrue(!body.hasNonNull("data") && (code404 || status404)
                    && (!body.has("code") || code404) && (!body.has("status") || status404),
                    "missing API returned an unrelated result");
        }

        void ready() {
            JsonNode data = success(200);
            assertTrue("UP".equals(data.path("status").textValue()) && "UP".equals(data.path("database").textValue()),
                    "application or management database not ready");
        }

        void rejected(int http, String messageKey) {
            envelope(http, http);
            assertTrue(messageKey.equals(body.path("messageKey").textValue()) && !body.hasNonNull("data"),
                    "expected rejection: " + messageKey);
        }
    }

    static String assetId(long actor, String key) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(
                ("etl-file-v1\n" + actor + "\n" + key).getBytes(StandardCharsets.UTF_8));
        bytes[6] = (byte) (0x80 | (bytes[6] & 15));
        bytes[8] = (byte) (0x80 | (bytes[8] & 63));
        ByteBuffer id = ByteBuffer.wrap(bytes);
        return new UUID(id.getLong(), id.getLong()).toString();
    }

    static String sha256(int size) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] block = block();
        for (int offset = 0; offset < size; offset += BLOCK) sha.update(block, 0, Math.min(size - offset, BLOCK));
        return String.format(Locale.ROOT, "%064x", new BigInteger(1, sha.digest()));
    }

    static void writePayload(OutputStream out, int size, boolean slow) throws IOException, InterruptedException {
        byte[] block = block();
        for (int offset = 0; offset < size; offset += BLOCK) {
            out.write(block, 0, Math.min(size - offset, BLOCK));
            if (slow && offset == 0) {
                out.flush();
                // Intentional on-wire idle gap: longer than the old default (60 s), below 120 s.
                TimeUnit.SECONDS.sleep(65);
            }
        }
    }

    private static byte[] block() {
        byte[] block = new byte[BLOCK];
        for (int i = 0; i < block.length; i++) block[i] = (byte) i;
        return block;
    }
}
