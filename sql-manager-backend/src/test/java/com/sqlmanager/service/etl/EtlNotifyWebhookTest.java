package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtlNotifyWebhookTest {

    @Test
    void webhookDeliversSignedPayloadAndRejectsNon2xx() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedSig = new AtomicReference<>();
        AtomicReference<String> receivedEvent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            receivedSig.set(exchange.getRequestHeaders().getFirst("X-DataForge-Signature"));
            receivedEvent.set(exchange.getRequestHeaders().getFirst("X-DataForge-Event"));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = exchange.getRequestBody()) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            }
            receivedBody.set(new String(out.toByteArray(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/fail", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String payload = "{\"runId\":\"r-1\",\"status\":\"SUCCEEDED\"}";
            EtlNotifyDispatcher.Delivery delivery = new EtlNotifyDispatcher.Delivery(
                    "n-1", "r-1", "RUN_TERMINAL", payload, 0);

            EtlNotifyDispatcher.Sink okSink = EtlNotifyDispatcher.webhookSink(
                    "http://127.0.0.1:" + port + "/ok", "top-secret", 3000, true);
            okSink.deliver(delivery);

            assertEquals(payload, receivedBody.get());
            assertEquals("RUN_TERMINAL", receivedEvent.get());
            assertEquals("sha256=" + EtlNotifyDispatcher.hmacSha256Hex("top-secret", payload.getBytes(StandardCharsets.UTF_8)),
                    receivedSig.get());

            // Non-2xx must fail so outbox retries
            EtlNotifyDispatcher.Sink failSink = EtlNotifyDispatcher.webhookSink(
                    "http://127.0.0.1:" + port + "/fail", "", 3000, true);
            IOException statusErr = assertThrows(IOException.class, () -> failSink.deliver(delivery));
            assertTrue(statusErr.getMessage().contains("500"));

            // SSRF guard must block localhost when allowPrivateIps=false
            EtlNotifyDispatcher.Sink ssrfSink = EtlNotifyDispatcher.webhookSink(
                    "http://127.0.0.1:" + port + "/ok", "", 3000, false);
            IOException ssrfErr = assertThrows(IOException.class, () -> ssrfSink.deliver(delivery));
            assertTrue(ssrfErr.getMessage().contains("blocked private/local address"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sanitizeHeapOptionRejectsUnsafeArguments() {
        assertEquals("512m", EtlRunService.sanitizeHeapOption("512m", "256m"));
        assertEquals("2G", EtlRunService.sanitizeHeapOption("2G", "256m"));
        assertEquals("256m", EtlRunService.sanitizeHeapOption("512m -XX:+Evil", "256m"));
        assertEquals("256m", EtlRunService.sanitizeHeapOption("", "256m"));
    }
}
