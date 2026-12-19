package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtlR5MultiBranchAndXlsxTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ArrayNode baseFields() {
        ArrayNode fields = MAPPER.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "tags").put("type", "STRING").put("nullable", false).put("maxLength", 128);
        fields.addObject().put("name", "phone").put("type", "STRING").put("nullable", true).put("maxLength", 32);
        return fields;
    }

    @Test
    void secretRefValidationAcceptsVersionedAtSignAndRejectsInvalid() {
        assertTrue(EtlRouteOutboundContract.isValidSecretRef("secret://00000000-0000-8000-8000-000000000001@2"));
        assertTrue(EtlRouteOutboundContract.isValidSecretRef("secret:api-key@1"));
        assertFalse(EtlRouteOutboundContract.isValidSecretRef("secret://bad$chars"));
        assertFalse(EtlRouteOutboundContract.isValidSecretRef(""));
        assertTrue(EtlRouteOutboundContract.isAnySource("JDBC_SOURCE"));
        assertTrue(EtlRouteOutboundContract.isAnySource("HTTP_SOURCE"));
        assertTrue(EtlRouteOutboundContract.isAnySource("FILE_SOURCE"));
        assertTrue(EtlRouteOutboundContract.isAnySink("FILE_SINK"));
    }

    @Test
    void xlsxFormatAndArtifactCapabilitiesAreRegistered() {
        assertEquals(EtlArtifactFormat.XLSX, EtlArtifactFormat.fromCapability("file-output-v10"));
        assertEquals(EtlArtifactFormat.XLSX, EtlArtifactFormat.fromCapability("http-file-output-v11"));
        assertEquals(EtlArtifactFormat.XLSX, EtlArtifactFormat.fromCapability("jdbc-file-output-v12"));
        assertEquals(".xlsx", EtlArtifactFormat.XLSX.extension());
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                EtlArtifactFormat.XLSX.contentType());
    }

    @Test
    void chainPlannerDerivesP5TransformSchemas() {
        ArrayNode fields = baseFields();

        ObjectNode unnestNode = MAPPER.createObjectNode().put("id", "s1").put("kind", "UNNEST");
        unnestNode.putObject("config").put("sourceField", "tags").put("targetField", "tag").put("delimiter", ",");
        ObjectNode expanded = EtlChainPlanner.step(unnestNode, fields, 65536);
        ArrayNode expandedFields = (ArrayNode) expanded.get("outputFields");
        assertEquals(4, expandedFields.size());
        assertEquals("tag", expandedFields.get(3).path("name").asText());

        ObjectNode maskNode = MAPPER.createObjectNode().put("id", "s2").put("kind", "MASK");
        maskNode.putObject("config").putArray("rules").addObject()
                .put("field", "phone").put("strategy", "CUSTOM").put("prefixKeep", 2).put("suffixKeep", 2);
        ArrayNode maskedFields = (ArrayNode) EtlChainPlanner.step(maskNode, expandedFields, 65536).get("outputFields");
        assertEquals(4, maskedFields.size());

        ObjectNode exprNode = MAPPER.createObjectNode().put("id", "s3").put("kind", "EXPRESSION");
        exprNode.putObject("config").putArray("rules").addObject()
                .put("targetField", "tag_upper").put("expression", "UPPER(tag)").put("type", "STRING");
        ArrayNode exprFields = (ArrayNode) EtlChainPlanner.step(exprNode, maskedFields, 65536).get("outputFields");
        assertEquals(5, exprFields.size());
        assertEquals("tag_upper", exprFields.get(4).path("name").asText());

        ObjectNode jsonNode = MAPPER.createObjectNode().put("id", "s4").put("kind", "JSON_EXTRACT");
        jsonNode.putObject("config").put("sourceField", "tags").putArray("extractions").addObject()
                .put("path", "$.code").put("targetField", "code");
        ArrayNode jsonFields = (ArrayNode) EtlChainPlanner.step(jsonNode, exprFields, 65536).get("outputFields");
        assertEquals(6, jsonFields.size());
        assertEquals("code", jsonFields.get(5).path("name").asText());
    }

    @Test
    void dagContractAndPlannerCompileHttpSourceRouteP5AndFileSinkXlsx() {
        ObjectNode graph = MAPPER.createObjectNode();
        graph.put("protocolVersion", 2);
        ArrayNode nodes = graph.putArray("nodes");

        ObjectNode httpSrc = nodes.addObject().put("id", "src_http").put("kind", "HTTP_SOURCE");
        ObjectNode httpCfg = httpSrc.putObject("config");
        httpCfg.put("url", "https://api.example.com/events")
                .put("format", "JSON_ARRAY")
                .put("maxBytes", 1048576)
                .put("secretRef", "secret://http-src@1")
                .put("authType", "BEARER")
                .set("fields", baseFields());

        ObjectNode unnestNode = nodes.addObject().put("id", "step_unnest").put("kind", "UNNEST");
        unnestNode.putObject("config").put("sourceField", "tags").put("targetField", "tag").put("delimiter", ",");

        ObjectNode routeNode = nodes.addObject().put("id", "step_route").put("kind", "ROUTE");
        ObjectNode routeCfg = routeNode.putObject("config");
        routeCfg.put("matchMode", "FIRST_MATCH").put("defaultPort", "default");
        ArrayNode cases = routeCfg.putArray("cases");
        ObjectNode c0 = cases.addObject().put("port", "case_0").put("label", "VIP");
        c0.putObject("predicate").put("op", "EQ").put("field", "tag").put("value", "vip");

        ObjectNode httpSink = nodes.addObject().put("id", "sink_http").put("kind", "HTTP_SINK");
        httpSink.putObject("config")
                .put("url", "https://hooks.example.com/vip")
                .put("method", "POST")
                .put("secretRef", "secret://http-sink@1")
                .put("timeoutSeconds", 15);

        ObjectNode fileSink = nodes.addObject().put("id", "sink_xlsx").put("kind", "FILE_SINK");
        fileSink.putObject("config")
                .put("format", "XLSX");

        ArrayNode edges = graph.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "src_http").put("sourcePort", "out")
                .put("target", "step_unnest").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "step_unnest").put("sourcePort", "out")
                .put("target", "step_route").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "step_route").put("sourcePort", "case_0")
                .put("target", "sink_http").put("targetPort", "in");
        edges.addObject().put("id", "e4").put("source", "step_route").put("sourcePort", "default")
                .put("target", "sink_xlsx").put("targetPort", "in");

        assertTrue(EtlDagContract.applies(graph));
        ObjectNode normalized = EtlDagContract.validate(graph);
        assertEquals(5, normalized.path("nodes").size());

        ObjectNode frozenHttp = MAPPER.createObjectNode();
        frozenHttp.put("nodeId", "src_http").put("kind", "HTTP_SOURCE")
                .put("url", "https://api.example.com/events")
                .put("format", "JSON_ARRAY")
                .put("secretRef", "secret://http-src@1")
                .put("authType", "BEARER")
                .set("fields", baseFields());
        frozenHttp.putObject("pagination").put("mode", "NONE");
        frozenHttp.putObject("budgets").put("maxRows", 1000).put("maxPages", 1)
                .put("maxBytes", 1048576).put("timeoutSeconds", 30);

        Map<String, JsonNode> frozenSources = Collections.singletonMap("src_http", frozenHttp);
        ObjectNode compiled = EtlDagPlanner.compile(normalized, null, frozenSources);
        assertEquals("file-dag-v7", EtlDagPlanner.capability(normalized));
        assertEquals(2, compiled.path("steps").size());
        assertEquals(2, compiled.path("sinks").size());
    }

    @Test
    void sealStartEncryptsSecretsAndRemovesPlaintextFromOuterFrame() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair pair = kpg.generateKeyPair();

        ObjectNode start = MAPPER.createObjectNode();
        start.put("type", "START");
        start.put("protocolVersion", 1);
        start.put("runId", "00000000-0000-8000-8000-000000000099");
        start.put("generation", 1L);
        start.put("snapshotHash", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        start.put("nonce", "cccccccccccccccccccccccccccccccc");
        start.putObject("snapshot").put("protocolVersion", 2).put("capabilityVersion", "file-dag-v7");
        start.putArray("connections");
        start.putObject("secrets").put("secret://demo@1", "top-secret-token-xyz");

        ObjectNode sealed = EtlWorkerProtocol.sealStart(start, pair.getPublic(), new SecureRandom());
        assertFalse(sealed.has("secrets"));
        assertFalse(sealed.toString().contains("top-secret-token-xyz"));
        assertTrue(sealed.has("sealedConnections"));

        JsonNode env = sealed.path("sealedConnections");
        byte[] wrapped = Base64.getDecoder().decode(env.path("wrappedKey").asText());
        byte[] iv = Base64.getDecoder().decode(env.path("iv").asText());
        byte[] ct = Base64.getDecoder().decode(env.path("ciphertext").asText());

        PrivateKey priv = pair.getPrivate();
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.DECRYPT_MODE, priv, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] aesKey = rsa.doFinal(wrapped);

        java.io.ByteArrayOutputStream aadOut = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(aadOut)) {
            for (String part : new String[]{
                    "00000000-0000-8000-8000-000000000099", "1",
                    "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                    "cccccccccccccccccccccccccccccccc"}) {
                byte[] b = part.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                dos.writeInt(b.length);
                dos.write(b);
            }
        }
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
        aes.updateAAD(aadOut.toByteArray());
        JsonNode plain = MAPPER.readTree(aes.doFinal(ct));
        assertEquals("top-secret-token-xyz", plain.path("secrets").path("secret://demo@1").asText());
    }

    @Test
    void protocolAllowsSingleAndFiveSinkV7AndPartiallyCommittedAndRejectsUnknownSink() throws Exception {
        List<String> five = Arrays.asList("s1", "s2", "s3", "s4", "s5");
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("status", "FAILED")
                .put("code", "WRITE_FAILED")
                .put("targetState", "PARTIALLY_COMMITTED")
                .put("readRows", 5).put("batchedRows", 5).put("valueBytes", 100).put("elapsedMillis", 12);
        ArrayNode sinks = frame.putArray("sinks");
        for (int i = 0; i < 5; i++) {
            ObjectNode s = sinks.addObject();
            boolean last = (i == 4);
            s.put("nodeId", five.get(i))
                    .put("status", last ? "FAILED" : "SUCCEEDED")
                    .put("code", last ? "WRITE_FAILED" : "NONE")
                    .put("targetState", last ? "PARTIALLY_COMMITTED" : "COMMITTED")
                    .put("readRows", 1).put("batchedRows", 1).put("valueBytes", 20).put("elapsedMillis", 2);
        }
        EtlWorkerProtocol.validateSinkSection(frame, five);

        // Single-sink v7 is also valid
        ObjectNode single = MAPPER.createObjectNode();
        single.put("status", "SUCCEEDED").put("code", "NONE").put("targetState", "COMMITTED")
                .put("readRows", 2).put("batchedRows", 2).put("valueBytes", 40).put("elapsedMillis", 3);
        single.putArray("sinks").addObject()
                .put("nodeId", "s1").put("status", "SUCCEEDED").put("code", "NONE").put("targetState", "COMMITTED")
                .put("readRows", 2).put("batchedRows", 2).put("valueBytes", 40).put("elapsedMillis", 3);
        EtlWorkerProtocol.validateSinkSection(single, Collections.singletonList("s1"));

        // Negative control: mismatched sink node ID must be rejected
        assertThrows(Exception.class, () -> EtlWorkerProtocol.validateSinkSection(
                frame, Collections.singletonList("wrong_sink")));
    }

    @Test
    void nodeDiagnosticsLineageAndEnvironmentBindingSupportV7P5AndPlanSinks() {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("protocolVersion", 2);
        snapshot.put("capabilityVersion", "file-dag-v7");
        ObjectNode def = snapshot.putObject("definition");
        def.put("protocolVersion", 2);
        ArrayNode nodes = def.putArray("nodes");
        nodes.addObject().put("id", "src").put("kind", "FILE_SOURCE");
        nodes.addObject().put("id", "u1").put("kind", "UNNEST");
        nodes.addObject().put("id", "r1").put("kind", "ROUTE");
        nodes.addObject().put("id", "s1").put("kind", "HTTP_SINK");
        ArrayNode edges = def.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "src").put("sourcePort", "out").put("target", "u1").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "u1").put("sourcePort", "out").put("target", "r1").put("targetPort", "in");
        edges.addObject().put("id", "e3").put("source", "r1").put("sourcePort", "default").put("target", "s1").put("targetPort", "in");

        ObjectNode plan = snapshot.putObject("plan");
        plan.putArray("sources").addObject().put("nodeId", "src").set("fields", baseFields());
        ArrayNode afterUnnest = baseFields();
        afterUnnest.addObject().put("name", "tag").put("type", "STRING").put("nullable", true).put("maxLength", 128);
        ArrayNode steps = plan.putArray("steps");
        ObjectNode stU = steps.addObject().put("nodeId", "u1").put("kind", "UNNEST");
        stU.putObject("config").put("sourceField", "tags").put("targetField", "tag").put("delimiter", ",");
        stU.set("inputFields", baseFields());
        stU.set("outputFields", afterUnnest.deepCopy());
        ObjectNode stR = steps.addObject().put("nodeId", "r1").put("kind", "ROUTE");
        stR.putObject("config").put("matchMode", "FIRST_MATCH").put("defaultPort", "default").putArray("cases");
        stR.set("inputFields", afterUnnest.deepCopy());
        stR.set("outputFields", afterUnnest.deepCopy());

        ObjectNode sink1 = plan.putArray("sinks").addObject();
        sink1.put("nodeId", "s1").put("kind", "HTTP_SINK");
        sink1.putObject("config").put("url", "https://hooks.example.com/a").put("timeoutSeconds", 10);
        ArrayNode maps = sink1.putArray("mappings");
        maps.addObject().put("source", "id").put("target", "id");
        maps.addObject().put("source", "tag").put("target", "tag");

        ObjectNode rawDiag = MAPPER.createObjectNode();
        rawDiag.put("version", EtlNodeDiagnostics.VERSION);
        ArrayNode diagNodes = rawDiag.putArray("nodes");
        diagNodes.addObject().put("nodeId", "src").put("kind", "FILE_SOURCE").put("input", 2).put("output", 2).put("dropped", 0).put("rejected", 0).putNull("error");
        diagNodes.addObject().put("nodeId", "u1").put("kind", "UNNEST").put("input", 2).put("output", 6).put("dropped", 0).put("rejected", 0).putNull("error");
        diagNodes.addObject().put("nodeId", "r1").put("kind", "ROUTE").put("input", 6).put("output", 6).put("dropped", 0).put("rejected", 0).putNull("error");
        diagNodes.addObject().put("nodeId", "s1").put("kind", "HTTP_SINK").put("input", 6).put("output", 6).put("dropped", 0).put("rejected", 0).putNull("error");
        rawDiag.putArray("events");
        rawDiag.put("eventsTruncated", false);

        ObjectNode normalized = EtlNodeDiagnostics.normalize(rawDiag, snapshot);
        assertEquals(4, normalized.path("nodes").size());

        EtlLineage.Result lineage = EtlLineage.derive(snapshot);
        assertEquals(EtlLineage.STATIC_DERIVED, lineage.state);
        assertTrue(lineage.edges.size() >= 2);

        // EtlEnvironmentBinding.describe binds plan.sinks[] JDBC entries without throwing
        ObjectNode jdbcDef = MAPPER.createObjectNode();
        jdbcDef.put("protocolVersion", 2);
        jdbcDef.putArray("nodes").addObject().put("id", "sink_db").put("kind", "JDBC_SINK")
                .putObject("config").put("dataSourceRef", "prod-db");
        ObjectNode jdbcSnap = MAPPER.createObjectNode();
        ObjectNode jdbcPlan = jdbcSnap.putObject("plan");
        ObjectNode js = jdbcPlan.putArray("sinks").addObject();
        js.put("nodeId", "sink_db").put("kind", "JDBC_SINK")
                .put("connectionId", 10L)
                .put("configurationHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .put("tableIdentity", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                .put("serverIdentity", "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
                .put("schema", "app").put("table", "orders");
        EtlEnvironment env = new EtlEnvironment("dev", "Dev");
        ObjectNode described = EtlEnvironmentBinding.describe(jdbcDef, jdbcSnap, env);
        assertEquals(1, described.path("entries").size());
        assertEquals("sink_db", described.path("entries").get(0).path("nodeId").asText());
        assertEquals("REF", described.path("entries").get(0).path("mode").asText());
    }

    @Test
    void v7FileSinkProtocolRequiresArtifactDescriptorOnAfterCommit() throws Exception {
        String runId = "12345678-1234-4123-8123-1234567890ab";
        String hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String nonce = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        EtlWorkerProtocol protocol = new EtlWorkerProtocol(runId, 1L, hash, nonce,
                null, 2, Arrays.asList("s_xlsx"), false,
                Collections.singletonMap("s_xlsx", EtlArtifactFormat.XLSX));

        ObjectNode before = MAPPER.createObjectNode().put("protocolVersion", 1).put("type", "BEFORE_COMMIT")
                .put("runId", runId).put("generation", 1).put("snapshotHash", hash).put("nonce", nonce)
                .put("seq", 1).put("sinkNodeId", "s_xlsx");
        ObjectNode afterValid = MAPPER.createObjectNode().put("protocolVersion", 1).put("type", "AFTER_COMMIT")
                .put("runId", runId).put("generation", 1).put("snapshotHash", hash).put("nonce", nonce)
                .put("seq", 2).put("sinkNodeId", "s_xlsx");
        afterValid.putObject("artifact")
                .put("artifactId", EtlFileOutputContract.artifactId(runId, 1L, hash, "s_xlsx"))
                .put("nodeId", "s_xlsx").put("format", "XLSX").put("sizeBytes", 128)
                .put("sha256", "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
                .put("rowCount", 2);
        byte[] stream = (before.toString() + "\n" + afterValid.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(stream);
        assertEquals("BEFORE_COMMIT", protocol.read(in).path("type").asText());
        ObjectNode parsedAfter = protocol.read(in);
        assertEquals("AFTER_COMMIT", parsedAfter.path("type").asText());
        assertEquals("XLSX", parsedAfter.path("artifact").path("format").asText());

        // Negative control: v7 FILE_SINK AFTER_COMMIT missing artifact must fail protocol validation
        EtlWorkerProtocol negativeProtocol = new EtlWorkerProtocol(runId, 1L, hash, nonce,
                null, 2, Arrays.asList("s_xlsx"), false,
                Collections.singletonMap("s_xlsx", EtlArtifactFormat.XLSX));
        ObjectNode afterMissing = MAPPER.createObjectNode().put("protocolVersion", 1).put("type", "AFTER_COMMIT")
                .put("runId", runId).put("generation", 1).put("snapshotHash", hash).put("nonce", nonce)
                .put("seq", 2).put("sinkNodeId", "s_xlsx");
        byte[] badStream = (before.toString() + "\n" + afterMissing.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayInputStream badIn = new java.io.ByteArrayInputStream(badStream);
        assertEquals("BEFORE_COMMIT", negativeProtocol.read(badIn).path("type").asText());
        assertThrows(java.io.IOException.class, () -> negativeProtocol.read(badIn));
    }
}
