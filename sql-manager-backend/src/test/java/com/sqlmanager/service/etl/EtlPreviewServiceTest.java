package com.sqlmanager.service.etl;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.util.RawValue;
import com.sqlmanager.common.security.DataSourcePasswordCipher;
import com.sqlmanager.common.security.JdbcConnectionFactory;
import com.sqlmanager.config.RoleAuthorizationInterceptor;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.controller.EtlPreviewController;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EtlPreviewServiceTest {
    private static final String FLOW = "11111111-1111-4111-8111-111111111111";
    private static final String ASSET = "12345678-1234-8123-8123-123456789abc";
    private static final String SHA = "abababababababababababababababababababababababababababababababab";
    private static final String STORAGE = "cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd";

    private EtlFlowStore flowStore;
    private EtlFileStore fileStore;
    private EtlHttpPolicy httpPolicy;
    private DataSourceMapper dataSources;
    private JdbcConnectionFactory jdbcFactory;
    private DataSourcePasswordCipher cipher;
    private RuntimeExecutionGate gate;
    private EtlJdbcCompiler jdbcCompiler;
    private EtlPreviewCompiler previewCompiler;
    private EtlPreviewService previewService;

    @BeforeEach
    void setUp() {
        flowStore = mock(EtlFlowStore.class);
        fileStore = mock(EtlFileStore.class);
        httpPolicy = new EtlHttpPolicy("");
        dataSources = mock(DataSourceMapper.class);
        jdbcFactory = mock(JdbcConnectionFactory.class);
        cipher = mock(DataSourcePasswordCipher.class);
        gate = mock(RuntimeExecutionGate.class);
        when(gate.isReady()).thenReturn(true);

        Map<String, Object> inspected = new LinkedHashMap<>();
        inspected.put("assetId", ASSET);
        inspected.put("sizeBytes", Long.valueOf(128L));
        inspected.put("sha256", SHA);
        inspected.put("storageIdentity", STORAGE);
        when(fileStore.inspect(ASSET)).thenReturn(inspected);

        Map<String, Object> bootstrap = new LinkedHashMap<>(inspected);
        bootstrap.put("root", "/data/sql-manager/assets");
        when(fileStore.bootstrap(ASSET, 128L, SHA, STORAGE)).thenReturn(bootstrap);

        jdbcCompiler = new EtlJdbcCompiler(dataSources, jdbcFactory, gate, fileStore, httpPolicy, new EtlArtifactStore(""));
        previewCompiler = new EtlPreviewCompiler(jdbcCompiler, gate);
    }

    @AfterEach
    void tearDown() {
        if (previewService != null) {
            previewService.shutdown();
        }
    }

    @Test
    void compilerProducesZeroTargetKeysZeroSinkConnectionsAndRejectsSinkDagAndRejectAction() {
        ObjectNode def = fileChainDefinition(false);
        EtlPreviewCompiler.CompiledPreview srcPreview = previewCompiler.compile(def, "source", null);
        assertEquals("file-preview-v1", srcPreview.capabilityVersion);
        assertEquals(0, srcPreview.snapshot.withArray("targetKeys").size());
        assertEquals(0, srcPreview.snapshot.withArray("connections").size());
        assertEquals(0, srcPreview.snapshot.path("plan").withArray("steps").size());
        verifyNoInteractions(jdbcFactory, dataSources);

        EtlPreviewCompiler.CompiledPreview stepPreview = previewCompiler.compile(def, "filter_1",
                JsonNodeFactory.instance.objectNode().put("maxSampleRows", 5).put("maxReadRows", 50));
        assertEquals(1, stepPreview.snapshot.path("plan").withArray("steps").size());
        assertEquals(5, stepPreview.maxSampleRows);
        assertEquals(50, stepPreview.maxReadRows);
        assertEquals(2, stepPreview.prefixNodes.size());

        // Sink node is rejected 422
        EtlFlowException sinkErr = assertThrows(EtlFlowException.class,
                () -> previewCompiler.compile(def, "sink", null));
        assertEquals(422, sinkErr.getStatus());
        assertEquals("ETL_PREVIEW_NODE_UNSUPPORTED", sinkErr.getCode());

        // ASSERT with REJECT quality action in prefix is rejected 422, while source before it is still allowed!
        ObjectNode rejectDef = fileChainDefinition(true);
        assertNotNull(previewCompiler.compile(rejectDef, "source", null));
        EtlFlowException rejectErr = assertThrows(EtlFlowException.class,
                () -> previewCompiler.compile(rejectDef, "guard_reject", null));
        assertEquals(422, rejectErr.getStatus());
        assertEquals("ETL_PREVIEW_NODE_UNSUPPORTED", rejectErr.getCode());
    }

    @Test
    void endToEndControllerAndServicePreserveAll18KeysAndExactDecimalUnderNonNullJacksonAndEnforceRbac() throws Exception {
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("id", FLOW);
        draft.put("revision", Long.valueOf(3L));
        draft.put("definition", fileChainDefinition(false));
        when(flowStore.getDraftForValidation(FLOW, 3L)).thenReturn(draft);

        previewService = new EtlPreviewService(flowStore, previewCompiler, fileStore, httpPolicy,
                dataSources, cipher, gate, "synthetic:java", "synthetic:worker.jar",
                command -> fakePreviewWorker(false, null));

        ObjectMapper nonNullMapper = new ObjectMapper()
                .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
        MockMvc http = MockMvcBuilders.standaloneSetup(new EtlPreviewController(previewService, gate))
                .addInterceptors(new RoleAuthorizationInterceptor())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(nonNullMapper))
                .build();

        // VIEWER is forbidden (403)
        http.perform(post("/etl/flows/" + FLOW + "/previews")
                        .requestAttr("role", "VIEWER").requestAttr("userId", 9L)
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"nodeId\":\"filter_1\"}"))
                .andExpect(status().isForbidden());

        // Owner DBA creates preview (202)
        String createBody = http.perform(post("/etl/flows/" + FLOW + "/previews")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L)
                        .header("Idempotency-Key", "preview-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"nodeId\":\"filter_1\",\"budgets\":{\"maxSampleRows\":10}}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode created = nonNullMapper.readTree(createBody).get("data");
        assertEquals(18, created.size(), "All 18 keys including null fields must survive NON_NULL Jackson");
        String previewId = created.get("previewId").textValue();

        // Idempotent replay with same key & body returns 202; changed body returns 409
        http.perform(post("/etl/flows/" + FLOW + "/previews")
                        .requestAttr("role", "DBA").requestAttr("userId", 7L)
                        .header("Idempotency-Key", "preview-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"nodeId\":\"source\"}"))
                .andExpect(status().isConflict());

        // Poll until SUCCEEDED & CLEANED
        String finalRaw = null;
        JsonNode finalData = null;
        for (int i = 0; i < 40; i++) {
            MvcResult poll = http.perform(get("/etl/flows/" + FLOW + "/previews/" + previewId)
                            .requestAttr("role", "DBA").requestAttr("userId", 7L))
                    .andExpect(status().isOk())
                    .andReturn();
            finalRaw = poll.getResponse().getContentAsString(StandardCharsets.UTF_8);
            finalData = nonNullMapper.readTree(finalRaw).get("data");
            if ("CLEANED".equals(finalData.path("cleanupState").asText())) break;
            Thread.sleep(50L);
        }
        assertNotNull(finalData);
        assertEquals(18, finalData.size());
        assertEquals("SUCCEEDED", finalData.get("status").textValue());
        assertEquals("CLEANED", finalData.get("cleanupState").textValue());
        assertTrue(finalData.get("failureCode").isNull());
        assertTrue(finalData.get("truncated").booleanValue());
        assertEquals("SAMPLE_ROW_LIMIT", finalData.get("truncationReason").textValue());
        assertTrue(finalRaw.contains("9223372036854775807"), "Exact INT64 preserved: " + finalRaw);
        assertTrue(finalRaw.contains("12.3400"), "Exact DECIMAL trailing zero preserved: " + finalRaw);

        // Foreign DBA is forbidden (403), ADMIN is allowed (200)
        http.perform(get("/etl/flows/" + FLOW + "/previews/" + previewId)
                        .requestAttr("role", "DBA").requestAttr("userId", 88L))
                .andExpect(status().isForbidden());
        http.perform(get("/etl/flows/" + FLOW + "/previews/" + previewId)
                        .requestAttr("role", "ADMIN").requestAttr("userId", 1L))
                .andExpect(status().isOk());
    }

    @Test
    void cancellingRunningPreviewTerminatesChildAndMarksCleaned() throws Exception {
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("id", FLOW);
        draft.put("revision", Long.valueOf(1L));
        draft.put("definition", fileChainDefinition(false));
        when(flowStore.getDraftForValidation(FLOW, 1L)).thenReturn(draft);

        CountDownLatch workerBlocking = new CountDownLatch(1);
        previewService = new EtlPreviewService(flowStore, previewCompiler, fileStore, httpPolicy,
                dataSources, cipher, gate, "synthetic:java", "synthetic:worker.jar",
                command -> fakePreviewWorker(true, workerBlocking));

        ObjectNode created = previewService.createPreview(7L, FLOW, 1L, "source", null, "cancel-key-1");
        String previewId = created.get("previewId").textValue();
        assertTrue(workerBlocking.await(5L, TimeUnit.SECONDS));

        ObjectNode cancelled = previewService.cancelPreview(7L, "DBA", FLOW, previewId);
        assertEquals("CANCELLED", cancelled.get("status").textValue());
        assertEquals("CLEANED", cancelled.get("cleanupState").textValue());
        assertEquals("CANCELLED", cancelled.get("failureCode").textValue());
        assertTrue(cancelled.get("rows").isNull());
    }

    private static ObjectNode fileChainDefinition(boolean withReject) {
        ObjectNode def = JsonNodeFactory.instance.objectNode().put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        ObjectNode srcCfg = nodes.addObject().put("id", "source").put("kind", "FILE_SOURCE").putObject("config")
                .put("assetId", ASSET).put("format", "JSON_ARRAY");
        ArrayNode fields = srcCfg.putArray("fields");
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 30).put("scale", 4);
        fields.addObject().put("name", "note").put("type", "STRING").put("nullable", true).put("maxLength", 100);

        if (withReject) {
            ObjectNode guard = nodes.addObject().put("id", "guard_reject").put("kind", "ASSERT");
            ObjectNode gCfg = guard.putObject("config");
            gCfg.putObject("predicate").put("op", "GT").put("field", "id").put("value", 0);
            gCfg.putObject("quality").put("action", "REJECT");
        } else {
            ObjectNode filter = nodes.addObject().put("id", "filter_1").put("kind", "FILTER");
            filter.putObject("config").putObject("predicate").put("op", "GT").put("field", "id").put("value", 0);
        }
        nodes.addObject().put("id", "sink").put("kind", "FILE_SINK").putObject("config").put("format", "NDJSON");

        String midId = withReject ? "guard_reject" : "filter_1";
        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "source").put("sourcePort", "out").put("target", midId).put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", midId).put("sourcePort", "out").put("target", "sink").put("targetPort", "in");
        return def;
    }

    private static Process fakePreviewWorker(final boolean hangUntilKilled, final CountDownLatch entered) throws IOException {
        final PipedOutputStream parentWrites = new PipedOutputStream();
        final PipedInputStream workerReads = new PipedInputStream(parentWrites, 65536);
        final PipedOutputStream workerWrites = new PipedOutputStream();
        final PipedInputStream parentReads = new PipedInputStream(workerWrites, 65536);
        final AtomicBoolean alive = new AtomicBoolean(true);
        final CountDownLatch exited = new CountDownLatch(1);

        final Thread workerThread = new Thread(() -> {
            try {
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                kpg.initialize(2048);
                KeyPair kp = kpg.generateKeyPair();
                ObjectNode hello = JsonNodeFactory.instance.objectNode()
                        .put("protocolVersion", 1).put("type", "HELLO")
                        .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256").put("keyBits", 2048)
                        .put("publicKey", Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()));
                hello.putArray("diagnosticsVersions").add(1);
                hello.putArray("previewVersions").add(1);
                workerWrites.write((hello.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                workerWrites.flush();

                ObjectNode sealedStart = readLineJson(workerReads);
                decryptStartAndVerifyAad(sealedStart, kp.getPrivate());

                String runId = sealedStart.get("runId").textValue();
                String snapshotHash = sealedStart.get("snapshotHash").textValue();
                String nonce = sealedStart.get("nonce").textValue();
                String targetNodeId = sealedStart.at("/snapshot/plan/targetNodeId").textValue();

                if (hangUntilKilled) {
                    if (entered != null) entered.countDown();
                    while (alive.get()) {
                        Thread.sleep(50L);
                    }
                    return;
                }

                ObjectNode mayWrite = JsonNodeFactory.instance.objectNode()
                        .put("protocolVersion", 1).put("type", "MAY_WRITE")
                        .put("runId", runId).put("generation", 1L)
                        .put("snapshotHash", snapshotHash).put("nonce", nonce).put("seq", 1L);
                workerWrites.write((mayWrite.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                workerWrites.flush();
                readLineJson(workerReads);

                JsonNodeFactory exact = JsonNodeFactory.withExactBigDecimals(true);
                ObjectNode result = exact.objectNode()
                        .put("protocolVersion", 1).put("type", "PREVIEW_RESULT")
                        .put("runId", runId).put("generation", 1L)
                        .put("snapshotHash", snapshotHash).put("nonce", nonce).put("seq", 2L)
                        .put("status", "SUCCEEDED").put("code", "NONE")
                        .put("targetNodeId", targetNodeId)
                        .put("readRows", 5L).put("sampleRows", 1).put("valueBytes", 64L).put("elapsedMillis", 12L)
                        .put("truncated", true).put("truncationReason", "SAMPLE_ROW_LIMIT");
                result.set("fields", sealedStart.at("/snapshot/plan/outputFields").deepCopy());
                ArrayNode rows = result.putArray("rows");
                rows.addRawValue(new RawValue("{\"id\":9223372036854775807,\"amount\":12.3400,\"note\":null}"));
                ObjectNode diag = result.putObject("diagnostics").put("version", 1).put("eventsTruncated", false);
                ArrayNode diagNodes = diag.putArray("nodes");
                diagNodes.addObject().put("nodeId", "source").put("kind", "FILE_SOURCE")
                        .put("input", 5L).put("output", 5L).put("dropped", 0L).put("rejected", 0L).putNull("error");
                if ("filter_1".equals(targetNodeId)) {
                    diagNodes.addObject().put("nodeId", "filter_1").put("kind", "FILTER")
                            .put("input", 5L).put("output", 1L).put("dropped", 4L).put("rejected", 0L).putNull("error");
                }
                diag.putArray("events");

                workerWrites.write((result.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                workerWrites.flush();
                readLineJson(workerReads);
            } catch (Exception ignored) {
            } finally {
                alive.set(false);
                try { workerWrites.close(); } catch (IOException ignored) { }
                try { workerReads.close(); } catch (IOException ignored) { }
                exited.countDown();
            }
        }, "fake-preview-worker");
        workerThread.setDaemon(true);
        workerThread.start();

        return new Process() {
            @Override public OutputStream getOutputStream() { return parentWrites; }
            @Override public InputStream getInputStream() { return parentReads; }
            @Override public InputStream getErrorStream() { return new PipedInputStream(); }
            @Override public int waitFor() throws InterruptedException { exited.await(); return 0; }
            @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return exited.await(timeout, unit); }
            @Override public int exitValue() {
                if (alive.get()) throw new IllegalThreadStateException();
                return 0;
            }
            @Override public void destroy() {
                alive.set(false);
                workerThread.interrupt();
                try { parentWrites.close(); } catch (IOException ignored) { }
            }
            @Override public Process destroyForcibly() {
                destroy();
                return this;
            }
            @Override public boolean isAlive() { return alive.get(); }
        };
    }

    private static ObjectNode readLineJson(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        for (;;) {
            int b = in.read();
            if (b < 0 || b == '\n') break;
            buf.write(b);
        }
        return (ObjectNode) new ObjectMapper().readTree(buf.toByteArray());
    }

    private static void decryptStartAndVerifyAad(ObjectNode frame, PrivateKey key) throws Exception {
        JsonNode env = frame.get("sealedConnections");
        byte[] wrapped = Base64.getDecoder().decode(env.get("wrappedKey").textValue());
        byte[] iv = Base64.getDecoder().decode(env.get("iv").textValue());
        byte[] encrypted = Base64.getDecoder().decode(env.get("ciphertext").textValue());

        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.DECRYPT_MODE, key, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] aesKey = rsa.doFinal(wrapped);

        ByteArrayOutputStream aadBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(aadBytes)) {
            for (String f : new String[]{frame.get("runId").textValue(), "1",
                    frame.get("snapshotHash").textValue(), frame.get("nonce").textValue()}) {
                byte[] b = f.getBytes(StandardCharsets.UTF_8);
                out.writeInt(b.length);
                out.write(b);
            }
            ObjectNode binding = frame.deepCopy();
            binding.remove("connections");
            binding.remove("sealedConnections");
            byte[] p = ("etl-preview-start-v1\0" + EtlGraphContract.canonical(binding).toString()).getBytes(StandardCharsets.UTF_8);
            out.writeInt(p.length);
            out.write(p);
        }

        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
        aes.updateAAD(aadBytes.toByteArray());
        byte[] clear = aes.doFinal(encrypted);
        JsonNode payload = new ObjectMapper().readTree(clear);
        assertEquals(0, payload.path("connections").size());
    }
}
