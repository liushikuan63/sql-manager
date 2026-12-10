package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Types;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.security.spec.MGF1ParameterSpec;

final class RuntimeTestSupport {
    static final String MYSQL_ID = "mysql-server-id";
    static final String PG_ID = "1234567890123456789";
    static final String RUN = "12345678-1234-4234-9234-123456789abc";
    static final String NONCE = "a1".repeat(32);
    static final String CONFIG_SOURCE = "b2".repeat(32);
    static final String CONFIG_SINK = "c3".repeat(32);

    private RuntimeTestSupport() { }

    static ObjectNode start() {
        ObjectNode snapshot = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("capabilityVersion", "jdbc-batch-v1");
        ObjectNode definition = snapshot.putObject("definition").put("protocolVersion", 1);
        ArrayNode nodes = definition.putArray("nodes");
        nodes.addObject().put("id", "read").put("kind", "JDBC_SOURCE").putObject("config")
                .put("dataSourceId", 1).put("schema", "SourceDb").put("table", "input_rows").put("whereCondition", "amount >= 1.2300");
        ArrayNode mappings = nodes.addObject().put("id", "map").put("kind", "MAP").putObject("config").putArray("mappings");
        mappings.addObject().put("source", "amount").put("target", "total");
        mappings.addObject().put("source", "id").put("target", "row_id");
        ObjectNode budget = nodes.addObject().put("id", "write").put("kind", "JDBC_SINK").putObject("config")
                .put("dataSourceId", 2).put("schema", "public").put("table", "output_rows")
                .put("writeMode", "INSERT").put("batchSize", 200).put("maxRows", 10000)
                .put("timeoutSeconds", 300).put("maxValueBytes", 65536);
        ArrayNode edges = definition.putArray("edges");
        edges.addObject().put("id", "e1").put("source", "read").put("sourcePort", "out").put("target", "map").put("targetPort", "in");
        edges.addObject().put("id", "e2").put("source", "map").put("sourcePort", "out").put("target", "write").put("targetPort", "in");
        ObjectNode plan = snapshot.putObject("plan");
        ObjectNode source = frozen(true, "read", 1, "SourceDb", "", "input_rows", MYSQL_ID);
        source.put("whereCondition", "amount >= 1.2300");
        ArrayNode sourceColumns = (ArrayNode) source.get("columns");
        column(sourceColumns, "id", Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
        column(sourceColumns, "amount", Types.DECIMAL, "DECIMAL", 30, 8, false, "DECIMAL");
        column(sourceColumns, "opaque", Types.OTHER, "JSON", 0, 0, true, "UNSUPPORTED");
        source.withArray("primaryKeys").add("id");
        ObjectNode sink = frozen(false, "write", 2, "warehouse", "public", "output_rows", PG_ID);
        ArrayNode sinkColumns = (ArrayNode) sink.get("columns");
        column(sinkColumns, "row_id", Types.BIGINT, "int8", 19, 0, false, "INT64");
        column(sinkColumns, "total", Types.NUMERIC, "numeric", 38, 10, false, "DECIMAL");
        column(sinkColumns, "computed", Types.OTHER, "jsonb", 0, 0, true, "UNSUPPORTED").put("generated", true);
        sink.withArray("primaryKeys").add("row_id");
        plan.set("source", source); plan.set("sink", sink);
        plan.set("mappings", mappings.deepCopy()); plan.set("budgets", budget.deepCopy());
        ArrayNode connections = snapshot.putArray("connections");
        connections.addObject().put("id", 1).put("configurationHash", CONFIG_SOURCE).put("credentialRef", "datasource:1");
        connections.addObject().put("id", 2).put("configurationHash", CONFIG_SINK).put("credentialRef", "datasource:2");
        snapshot.putArray("targetKeys").add(sink.get("tableIdentity").textValue());
        ObjectNode start = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("type", "START")
                .put("runId", RUN).put("generation", 7).put("nonce", NONCE);
        start.set("snapshot", snapshot);
        ArrayNode credentials = start.putArray("connections");
        credentials.addObject().put("id", 1).put("url", "jdbc:mysql://127.0.0.1/SourceDb")
                .put("username", "private-user").put("password", "private-source-password");
        credentials.addObject().put("id", 2).put("url", "jdbc:postgresql://127.0.0.1/warehouse")
                .put("username", "private-user").put("password", "private-sink-password");
        return rehash(start);
    }

    static ObjectNode frozen(boolean mysql, String node, long id, String catalog, String schema, String table, String physicalId) {
        String server = WorkerJson.hash((mysql ? "MYSQL" : "POSTGRESQL") + "\u0000" + physicalId);
        String namespace = mysql ? catalog : catalog + "\u0000" + schema;
        ObjectNode result = WorkerJson.JSON.createObjectNode().put("nodeId", node).put("connectionId", id)
                .put("configurationHash", id == 1 ? CONFIG_SOURCE : CONFIG_SINK)
                .put("dialect", mysql ? "MYSQL" : "POSTGRESQL").put("catalog", catalog).put("schema", schema)
                .put("table", table).put("serverIdentity", server)
                .put("tableIdentity", WorkerJson.hash("jdbc-target-v1\u0000" + server + "\u0000" + namespace + "\u0000" + table))
                .put("driverName", mysql ? "MySQL Connector/J" : "PostgreSQL JDBC Driver")
                .put("driverVersion", mysql ? "8.0.33" : "42.7.1").put("serverMajorVersion", mysql ? 8 : 16);
        result.putArray("columns"); result.putArray("primaryKeys");
        return result;
    }

    static ObjectNode column(ArrayNode columns, String name, int sqlType, String typeName, int precision, int scale, boolean nullable, String type) {
        return columns.addObject().put("name", name).put("sqlType", sqlType).put("typeName", typeName)
                .put("precision", precision).put("scale", scale).put("nullable", nullable)
                .put("autoIncrement", false).put("generated", false).put("defaultPresent", false)
                .put("unsigned", false).put("type", type);
    }

    static ObjectNode rehash(ObjectNode frame) {
        return frame.put("snapshotHash", WorkerJson.snapshotHash(frame.get("snapshot")));
    }

    /** A well-formed optional {@code definition.parameters} array; the worker never inspects elements. */
    static ArrayNode definitionParameters() {
        ArrayNode parameters = WorkerJson.JSON.createArrayNode();
        parameters.addObject().put("name", "threshold").put("type", "INT64").put("required", false);
        return parameters;
    }

    /** Non-array {@code definition.parameters} values that must be rejected by every plan parser. */
    static List<JsonNode> nonArrayParameters() {
        return List.of(WorkerJson.JSON.createObjectNode().put("name", "threshold"),
                WorkerJson.JSON.getNodeFactory().textNode("threshold"),
                WorkerJson.JSON.getNodeFactory().nullNode(),
                WorkerJson.JSON.getNodeFactory().numberNode(1),
                WorkerJson.JSON.getNodeFactory().booleanNode(true));
    }

    /** Binds {@code definition.parameters} and rehashes so only the parser under test can reject it. */
    static ObjectNode parameters(ObjectNode frame, JsonNode value) {
        ((ObjectNode) frame.at("/snapshot/definition")).set(WorkerJson.PARAMETERS, value.deepCopy());
        return rehash(frame);
    }

    /** Definition-level reference used by every REF-mode binding fixture. */
    static final String DATA_SOURCE_REF = "prod-main";
    static final String PLAN_BUDGETS = "/snapshot/plan/budgets";

    /** Pointer to a definition node's {@code config}, independent of the fixture's node order. */
    static String bindingConfig(ObjectNode frame, String nodeId) {
        ArrayNode nodes = (ArrayNode) frame.at("/snapshot/definition/nodes");
        for (int i = 0; i < nodes.size(); i++) {
            if (nodeId.equals(nodes.get(i).path("id").asText())) {
                return "/snapshot/definition/nodes/" + i + "/config";
            }
        }
        throw new AssertionError("MISSING_TEST_NODE " + nodeId);
    }

    /** Rewrites each definition/budget config from ID mode to REF mode and rehashes the frame. */
    static ObjectNode refBindings(ObjectNode frame, String... pointers) {
        for (String pointer : pointers) {
            ObjectNode config = (ObjectNode) frame.at(pointer);
            config.remove(WorkerJson.DATA_SOURCE_ID);
            config.put(WorkerJson.DATA_SOURCE_REF, DATA_SOURCE_REF);
        }
        return rehash(frame);
    }

    /**
     * REF-mode selector mutations every parser must reject: id+ref, neither key, explicit null,
     * blank, non-text, over-long, and an id-only selector that no longer matches the frozen plan.
     */
    static List<Consumer<ObjectNode>> refBindingRejections(String... pointers) {
        List<Consumer<ObjectNode>> changes = new ArrayList<>();
        for (String pointer : pointers) {
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).put(WorkerJson.DATA_SOURCE_ID, 9));
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).remove(WorkerJson.DATA_SOURCE_REF));
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).putNull(WorkerJson.DATA_SOURCE_REF));
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).put(WorkerJson.DATA_SOURCE_REF, " "));
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).put(WorkerJson.DATA_SOURCE_REF, 9));
            changes.add(frame -> ((ObjectNode) frame.at(pointer)).put(WorkerJson.DATA_SOURCE_REF, "r".repeat(129)));
            changes.add(frame -> {
                ObjectNode config = (ObjectNode) frame.at(pointer);
                config.remove(WorkerJson.DATA_SOURCE_REF);
                config.put(WorkerJson.DATA_SOURCE_ID, 9);
            });
        }
        return changes;
    }

    /** An unknown definition/budget key beside the binding selector must still be rejected. */
    static Consumer<ObjectNode> unknownBindingKey(String pointer) {
        return frame -> ((ObjectNode) frame.at(pointer)).put("unexpected", true);
    }

    static ObjectNode ack(ObjectNode start, long seq, String decision) {
        ObjectNode result = WorkerJson.JSON.createObjectNode().put("protocolVersion", 1).put("type", "ACK");
        for (String field : List.of("runId", "generation", "snapshotHash", "nonce")) result.set(field, start.get(field).deepCopy());
        return result.put("seq", seq).put("decision", decision);
    }

    static byte[] line(JsonNode node) { return (node.toString() + "\n").getBytes(StandardCharsets.UTF_8); }
    static ByteArrayInputStream lines(JsonNode... nodes) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (JsonNode node : nodes) bytes.writeBytes(line(node));
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    static List<ObjectNode> wireFrames(ByteArrayOutputStream output) {
        return output.toString(StandardCharsets.UTF_8).lines().filter(s -> !s.isEmpty()).map(s -> {
            try { return WorkerJson.parse(s.getBytes(StandardCharsets.UTF_8)); }
            catch (IOException failure) { throw new AssertionError(failure); }
        }).toList();
    }

    static List<ObjectNode> frames(ByteArrayOutputStream output) {
        return wireFrames(output).stream().filter(frame -> !"HELLO".equals(frame.path("type").asText())).toList();
    }

    static ObjectNode sealForWorker(ObjectNode frame, ObjectNode hello) throws IOException {
        byte[] clear = null;
        byte[] contentKey = new byte[16];
        byte[] iv = new byte[12];
        byte[] encrypted = null;
        byte[] wrapped = null;
        try {
            byte[] publicKey = Base64.getDecoder().decode(hello.path("publicKey").asText());
            var recipient = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(publicKey));
            ObjectNode payload = WorkerJson.JSON.createObjectNode().set("connections", frame.path("connections").deepCopy());
            clear = WorkerJson.JSON.writeValueAsBytes(payload);
            SecureRandom random = new SecureRandom();
            random.nextBytes(contentKey);
            random.nextBytes(iv);
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(contentKey, "AES"), new GCMParameterSpec(128, iv));
            content.updateAAD(testAad(frame));
            encrypted = content.doFinal(clear);
            Cipher wrapping = Cipher.getInstance("RSA/ECB/OAEPPadding");
            wrapping.init(Cipher.ENCRYPT_MODE, recipient,
                    new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            wrapped = wrapping.doFinal(contentKey);
            ObjectNode result = frame.deepCopy();
            result.remove("connections");
            result.set("sealedConnections", WorkerJson.JSON.createObjectNode()
                    .put("keyAlgorithm", "RSA-OAEP-SHA256-MGF1-SHA256")
                    .put("contentAlgorithm", "AES-128-GCM")
                    .put("wrappedKey", Base64.getEncoder().encodeToString(wrapped))
                    .put("iv", Base64.getEncoder().encodeToString(iv))
                    .put("ciphertext", Base64.getEncoder().encodeToString(encrypted)));
            return result;
        } catch (GeneralSecurityException failure) {
            throw new IOException("TEST_HANDSHAKE_FAILED", failure);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            if (clear != null) Arrays.fill(clear, (byte) 0);
            if (encrypted != null) Arrays.fill(encrypted, (byte) 0);
            if (wrapped != null) Arrays.fill(wrapped, (byte) 0);
        }
    }

    private static byte[] testAad(ObjectNode frame) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            for (String value : List.of(frame.path("runId").asText(), frame.path("generation").asText(),
                    frame.path("snapshotHash").asText(), frame.path("nonce").asText())) {
                byte[] field = value.getBytes(StandardCharsets.UTF_8);
                output.writeInt(field.length);
                output.write(field);
            }
            if (frame.has("rejectArtifactVersion")) {
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("sealedConnections");
                byte[] value = ("etl-reject-start-v1\0" + WorkerJson.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            } else if (frame.has("previewVersion")) {
                ObjectNode binding = frame.deepCopy();
                binding.remove("connections");
                binding.remove("sealedConnections");
                byte[] value = ("etl-preview-start-v1\0" + WorkerJson.canonical(binding).toString())
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(value.length);
                output.write(value);
            }
        }
        return bytes.toByteArray();
    }

    /** Responds to actual emitted requests, not a precomputed number of MAY_WRITE checkpoints. */
    static final class ParentPipe extends InputStream {
        private final ByteArrayOutputStream output;
        private final ObjectNode start;
        private final Function<ObjectNode, String> decisions;
        private final Consumer<ObjectNode> mutateSealedStart;
        private ByteArrayInputStream segment = new ByteArrayInputStream(new byte[0]);
        private long last;
        private boolean eof;
        private boolean startSent;
        ParentPipe(ObjectNode start, ByteArrayOutputStream output, Function<ObjectNode, String> decisions) {
            this(start, output, decisions, sealed -> { });
        }
        ParentPipe(ObjectNode start, ByteArrayOutputStream output, Function<ObjectNode, String> decisions,
                   Consumer<ObjectNode> mutateSealedStart) {
            this.start = start; this.output = output; this.decisions = decisions; this.mutateSealedStart = mutateSealedStart;
        }
        private boolean ready() throws IOException {
            if (segment.available() > 0) return true;
            if (eof) return false;
            if (!startSent) {
                List<ObjectNode> emitted = wireFrames(output);
                if (emitted.size() != 1 || !"HELLO".equals(emitted.get(0).path("type").asText())) {
                    throw new IOException("INVALID_WORKER_HELLO");
                }
                ObjectNode sealed = sealForWorker(start, emitted.get(0));
                mutateSealedStart.accept(sealed);
                segment = new ByteArrayInputStream(line(sealed));
                startSent = true;
                return true;
            }
            List<ObjectNode> requests = frames(output);
            if (requests.isEmpty()) throw new IOException("NO_REQUEST");
            ObjectNode request = requests.get(requests.size() - 1);
            long seq = request.get("seq").longValue();
            if (seq <= last) throw new IOException("NO_NEW_REQUEST");
            last = seq;
            String decision = decisions.apply(request);
            if (decision == null) { eof = true; return false; }
            segment = new ByteArrayInputStream(line(ack(start, seq, decision)));
            return true;
        }
        @Override public int read() throws IOException { return ready() ? segment.read() : -1; }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            return ready() ? segment.read(bytes, offset, length) : -1;
        }
    }
}
