package com.sqlmanager.controller;

import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Offline checks for the opt-in network test. No application, sockets or real credentials. */
class EtlFileUploadProxyContractTest {
    @Test
    void refusesMissingFixtureCredentialsOrNonLocalPortBeforeOpeningAConnection() {
        Map<String, String> env = new HashMap<>();
        env.put("DF28_UPLOAD_PORT", "10000");
        env.put("DF28_UPLOAD_FIXTURE", "df28-isolated");
        env.put("DF28_UPLOAD_USER", UUID.randomUUID().toString());
        env.put("DF28_UPLOAD_PASSWORD", UUID.randomUUID().toString());
        assertEquals("http://127.0.0.1:10000/sql-manager/api", EtlFileUploadProxyIT.endpoint(env));
        for (String key : env.keySet()) {
            Map<String, String> incomplete = new HashMap<>(env);
            incomplete.remove(key);
            assertThrows(IllegalArgumentException.class, () -> EtlFileUploadProxyIT.endpoint(incomplete));
        }
        for (String port : new String[]{"0", "9080", "9999", "65536", "10000/other", "localhost:12345"}) {
            env.put("DF28_UPLOAD_PORT", port);
            assertThrows(IllegalArgumentException.class, () -> EtlFileUploadProxyIT.endpoint(env));
        }
        env.put("DF28_UPLOAD_PORT", "65535");
        assertEquals("http://127.0.0.1:65535/sql-manager/api", EtlFileUploadProxyIT.endpoint(env));
        for (String marker : new String[]{"df28-", "shared", "df28-a/b", "df28-a\r\n"}) {
            env.put("DF28_UPLOAD_FIXTURE", marker);
            assertThrows(IllegalArgumentException.class, () -> EtlFileUploadProxyIT.endpoint(env));
        }
    }

    @Test
    void checksWireBytesAgainstIndependentSha256VectorsWithoutBufferingWholeFiles() throws Exception {
        // Reference input: 00 01 ... fe ff repeated, cut at the indicated byte (no multipart framing).
        verifyPayload(1048576, "fbbab289f7f94b25736c58be46a994c441fd02552cc6022352e3d86d2fab7c83");
        verifyPayload(1048577, "607deb6eccbc844880b9d7b523751a4cdba0452727b885c74264bfe1fb7843e2");
        verifyPayload(1048578, "1a257c73d9bfefb11144111a029f625ef1fc7c94321c33dc49cf08f89faf9f35");
        verifyPayload(67108864, "281e519df3077b557c6b03f5da83c4e8d397219259615dd7c3308f89cae8f2a6");
        verifyPayload(67108865, "1c59ac3e75dad72b9911b18b7b02db7e848c6d8f04946284be2311f94a1f6a2f");
        assertEquals("8db3189c-fee7-8b8e-b3b3-02d3e24a7142", EtlFileUploadProxyIT.assetId(7, "df28-fixture"));
    }

    private static void verifyPayload(int length, String expected) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        class Sink extends OutputStream {
            int bytes;
            @Override public void write(int b) { digest.update((byte) b); bytes++; }
            @Override public void write(byte[] b, int off, int len) { digest.update(b, off, len); bytes += len; }
        }
        Sink sink = new Sink();
        EtlFileUploadProxyIT.writePayload(sink, length, false);
        assertEquals(length, sink.bytes);
        assertEquals(expected, String.format(Locale.ROOT, "%064x", new BigInteger(1, digest.digest())));
        assertEquals(expected, EtlFileUploadProxyIT.sha256(length));
    }

    @Test
    void requiresTrueReadinessAndDistinguishesProxyAndApplicationRejections() {
        reply(200, "{\"code\":0,\"data\":{\"status\":\"UP\",\"database\":\"UP\"}}").ready();
        assertThrows(AssertionError.class,
                () -> reply(200, "{\"code\":0,\"data\":{\"status\":\"UP\"}}").ready());
        assertThrows(AssertionError.class, () -> new EtlFileUploadProxyIT.Reply(200, "text/html",
                "<html>SPA</html>".getBytes(StandardCharsets.UTF_8)).ready());
        reply(404, "{\"status\":404,\"error\":\"Not Found\"}").missingRoute();
        assertThrows(AssertionError.class, () -> reply(200, "{\"code\":404}").missingRoute());
        assertThrows(AssertionError.class, () -> reply(404, "{\"status\":404,\"code\":0}").missingRoute());
        String proxy = "dfDeploy.proxyTooLarge";
        reply(413, "{\"code\":413,\"messageKey\":\"dfDeploy.proxyTooLarge\"}").rejected(413, proxy);
        assertThrows(AssertionError.class, () -> reply(413,
                "{\"code\":413,\"messageKey\":\"etl.error.ETL_FILE_SIZE_INVALID\"}").rejected(413, proxy));
        assertThrows(AssertionError.class, () -> reply(413, "{\"code\":413}").rejected(413, proxy));
        assertThrows(AssertionError.class, () -> reply(201, "{\"data\":{}}").success(201));
        String sensitive = UUID.randomUUID().toString();
        AssertionError invalid = assertThrows(AssertionError.class, () -> reply(200, "{\"token\":" + sensitive));
        assertTrue(invalid.getCause() == null && !invalid.getMessage().contains(sensitive));
    }

    private static EtlFileUploadProxyIT.Reply reply(int status, String json) {
        return new EtlFileUploadProxyIT.Reply(status, "application/json;charset=UTF-8",
                json.getBytes(StandardCharsets.UTF_8));
    }
}
