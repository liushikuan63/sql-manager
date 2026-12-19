package com.sqlmanager.etl.connector.file;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B9 verification: RemoteObjectStorageClient wires S3SigV4Signer on real PUT/GET HTTP requests,
 * rejects 3xx redirects and private/loopback SSRF endpoints on public API, and ParquetRecordCodec
 * honestly reports standard Apache Parquet unavailable instead of faking PAR1.
 */
public class R8B9ObjectStorageSigV4AndParquetTest {

    @Test
    public void s3SigV4PutAndGetRoundTripWithMockServerAndRejectRedirectsAndSsrf() throws Exception {
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<String> capturedDate = new AtomicReference<>();
        AtomicReference<String> capturedHash = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/my-bucket/data.csv", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedDate.set(exchange.getRequestHeaders().getFirst("x-amz-date"));
            capturedHash.set(exchange.getRequestHeaders().getFirst("x-amz-content-sha256"));
            if ("PUT".equals(exchange.getRequestMethod())) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                store.put("/my-bucket/data.csv", body);
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            } else if ("GET".equals(exchange.getRequestMethod())) {
                byte[] body = store.getOrDefault("/my-bucket/data.csv", new byte[0]);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
        });
        server.createContext("/my-bucket/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String endpoint = "http://127.0.0.1:" + port;
            RemoteObjectStorageClient.S3Credentials creds = new RemoteObjectStorageClient.S3Credentials(
                    endpoint, "us-east-1", "AKIAEXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY");
            byte[] payload = "id,name\n1,alice\n".getBytes(StandardCharsets.UTF_8);
            Instant fixedTs = Instant.parse("2026-12-16T12:00:00Z");

            // PUT signed via S3SigV4Signer
            RemoteObjectStorageClient.putS3ObjectInternal(
                    "s3://my-bucket/data.csv", creds, payload, "text/csv", 5000, fixedTs, true);
            Map<String, String> expectedPutHeaders = S3SigV4Signer.signHeaders(
                    "PUT", "127.0.0.1:" + port, "/my-bucket/data.csv", "",
                    "us-east-1", creds.accessKey(), creds.secretKey(), payload, fixedTs);
            assertEquals(expectedPutHeaders.get("Authorization"), capturedAuth.get());
            assertEquals("20261216T120000Z", capturedDate.get());
            assertEquals(S3SigV4Signer.sha256Hex(payload), capturedHash.get());

            // GET signed via S3SigV4Signer
            byte[] fetched = RemoteObjectStorageClient.getS3ObjectInternal(
                    "s3://my-bucket/data.csv", creds, 5000, fixedTs, true);
            assertArrayEquals(payload, fetched);

            // Negative control 1: 302 redirect is strictly rejected (never followed)
            IOException redirEx = assertThrows(IOException.class, () ->
                    RemoteObjectStorageClient.getS3ObjectInternal(
                            "s3://my-bucket/redirect", creds, 5000, fixedTs, true));
            assertTrue(redirEx.getMessage().contains("redirect"));

            // Negative control 2: public API blocks cloud metadata SSRF (169.254.169.254)
            RemoteObjectStorageClient.S3Credentials metadataCreds = new RemoteObjectStorageClient.S3Credentials(
                    "http://169.254.169.254", "us-east-1", "AKIAEXAMPLE", "secret");
            IOException ssrfEx = assertThrows(IOException.class, () ->
                    RemoteObjectStorageClient.getS3Object("s3://my-bucket/data.csv", metadataCreds, 5000));
            assertTrue(ssrfEx.getMessage().toLowerCase().contains("blocked"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void standardParquetCapabilityIsHonestlyReportedFalse() {
        assertFalse(ParquetRecordCodec.isStandardParquetAvailable());
        assertEquals("DATAFORGE_COLUMNAR_GZIP_V1", ParquetRecordCodec.FORMAT_NAME);
        assertThrows(UnsupportedOperationException.class, ParquetRecordCodec::requireStandardParquet);
    }
}
