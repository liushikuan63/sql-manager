package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.file.FileRecordSource;
import com.sqlmanager.etl.connector.file.RecordFileLimits;
import com.sqlmanager.etl.connector.http.HttpEndpointPolicy;
import com.sqlmanager.etl.connector.jdbc.ExecutionHooks;
import com.sqlmanager.etl.connector.jdbc.JdbcDialect;
import com.sqlmanager.etl.connector.jdbc.RecordSource;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.defaultFields;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.mutateField;
import static com.sqlmanager.etl.runtime.FileRuntimeTestSupport.mutateMappings;
import static com.sqlmanager.etl.runtime.RuntimeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpSnapshotPlanTest {
    private static final String URL = "https://api.example.test/rows";
    private static final String ORIGIN = "https://api.example.test/";

    @Test void sourceMetricsRetainFrozenNodeIdentityWithoutReadingOrResolvingHttp() throws Exception {
        ObjectNode frame = httpFrame();
        object(frame, "/snapshot/definition/nodes/0").put("id", "actual_http_source");
        object(frame, "/snapshot/definition/edges/0").put("source", "actual_http_source");
        object(frame, "/snapshot/plan/source").put("nodeId", "actual_http_source");
        HttpSnapshotPlan plan = parse(rehash(frame));
        NodeMetrics metrics = new NodeMetrics();
        try (RecordSource source = plan.source(plan.policy(frame.get("http")), countingHooks(new AtomicInteger()), System.nanoTime(), metrics)) {
            var observed = metrics.snapshots().getFirst();
            assertEquals("actual_http_source", observed.nodeId());
            assertEquals("HTTP_SOURCE", observed.kind());
            assertEquals(0, observed.input()); assertEquals(0, observed.output());
        }
    }

    @Test void acceptsOptionalDefinitionParametersArrayAndRejectsAnythingElse() throws Exception {
        assertNotNull(parse(httpFrame()));
        HttpSnapshotPlan withParameters = parse(parameters(httpFrame(), definitionParameters()));
        assertEquals(URL, withParameters.url);
        assertEquals(2, withParameters.schema.size());
        assertEquals(2, parse(parameters(httpFrame(), WorkerJson.JSON.createArrayNode())).schema.size());
        for (com.fasterxml.jackson.databind.JsonNode invalid : nonArrayParameters()) {
            ObjectNode frame = parameters(httpFrame(), invalid);
            IOException failure = assertThrows(IOException.class, () -> parse(frame), invalid.toString());
            assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        }
        ObjectNode unknown = httpFrame();
        object(unknown, "/snapshot/definition").put("parameterz", definitionParameters());
        assertThrows(IOException.class, () -> parse(rehash(unknown)));
    }

    @Test void parsesAllFormatsFromInMemoryFramesWithOnlySinkConnectionsAndTargetKeys() throws Exception {
        for (FileRecordSource.Format format : FileRecordSource.Format.values()) {
            ObjectNode frame = httpFrame();
            object(frame, "/snapshot/definition/nodes/0/config").put("format", format.name());
            object(frame, "/snapshot/plan/source").put("format", format.name());
            ObjectNode decoded = WorkerJson.parse(line(rehash(frame)));
            HttpSnapshotPlan plan = parse(decoded);
            assertEquals(URL, plan.url);
            assertEquals(ORIGIN, plan.origin);
            assertEquals("http-public-v1", plan.policyId);
            assertEquals(WorkerJson.snapshotHash(decoded.at("/http/allowedOrigins")), plan.policyHash);
            assertEquals(RecordFileLimits.MAX_BYTES, plan.maxBytes);
            assertEquals(format, plan.format);
            assertEquals(2, plan.schema.size());
            assertEquals(plan.schema, plan.records.sourceSchema());
            assertEquals(JdbcDialect.POSTGRESQL16, plan.sink.jdbc.dialect());
            assertEquals(List.of("row_id"), plan.sink.jdbc.primaryKey());
            assertEquals("amount", plan.records.mappings().get(0).source());
            assertEquals(Set.of(2L), plan.connectionHashes.keySet());
            assertEquals(CONFIG_SINK, plan.connectionHashes.get(2L));
            assertEquals(1, decoded.at("/snapshot/connections").size());
            assertEquals(1, decoded.at("/snapshot/targetKeys").size());
            assertThrows(UnsupportedOperationException.class, () -> plan.connectionHashes.put(1L, CONFIG_SOURCE));
            assertNotNull(plan.policy(decoded.get("http")));
        }
    }

    @Test void canonicalizesOnlyDefinitionUrlsAndRequiresAlreadyCanonicalFrozenUrlsAndOrigins() throws Exception {
        for (String[] example : List.of(
                new String[]{"HTTPS://API.EXAMPLE.TEST:443/rows", URL},
                new String[]{"http://API.EXAMPLE.TEST:80/rows", "http://api.example.test/rows"},
                new String[]{"HTTPS://API.EXAMPLE.TEST:8443/rows", "https://api.example.test:8443/rows"},
                new String[]{"HTTPS://API.EXAMPLE.TEST:443/数据?q=中&cursor=a%2Fb", "https://api.example.test/%E6%95%B0%E6%8D%AE?q=%E4%B8%AD&cursor=a%2Fb"},
                new String[]{"https://API.EXAMPLE.TEST:443", ORIGIN})) {
            ObjectNode frame = httpFrame();
            setUrl(frame, example[0]);
            HttpSnapshotPlan plan = parse(frame);
            assertEquals(example[1], plan.url);
            assertEquals(HttpEndpointPolicy.canonicalOrigin(example[1]), plan.origin);
            assertNotNull(plan.policy(frame.get("http")));
        }
        reject(f -> object(f, "/snapshot/plan/source").put("url", "HTTPS://API.EXAMPLE.TEST:443/rows"));
        reject(f -> object(f, "/snapshot/plan/source").put("url", "https://api.example.test/数据"));
        for (String origin : List.of("https://API.EXAMPLE.TEST/", "https://api.example.test:443/",
                "https://api.example.test", URL, ORIGIN + "?query=x", "https://other.example.test/")) {
            reject(f -> object(f, "/snapshot/plan/source").put("origin", origin));
        }
    }

    @Test void parsePolicyAndSourceConstructionDoNotResolveNamesOpenTransportOrRebaseTinyBudgets() throws Exception {
        ObjectNode frame = httpFrame();
        setUrl(frame, "HTTPS://MUST-NOT-RESOLVE.EXAMPLE.INVALID:443/数据");
        setMaxBytes(frame, 1);
        ArrayNode fields = defaultFields();
        fields.add(field("STRING").put("maxLength", 1_048_576));
        setFields(frame, fields);
        setBudget(frame, "maxValueBytes", 1_048_576);
        HttpSnapshotPlan plan = parse(frame);
        HttpEndpointPolicy policy = plan.policy(frame.get("http"));
        assertEquals(1, plan.maxBytes);
        assertEquals(1_048_576, plan.records.budgets().maxValueBytes());
        assertEquals(8L * 1024 * 1024, plan.records.budgets().maxBatchBytes());
        assertEquals(10_000, plan.records.budgets().maxRows());
        AtomicInteger calls = new AtomicInteger();
        ExecutionHooks hooks = countingHooks(calls);
        long expiredStart = System.nanoTime() - TimeUnit.SECONDS.toNanos(601);
        RecordSource source = plan.source(policy, hooks, expiredStart);
        assertNotNull(source);
        assertEquals(0, calls.get());
        source.close(); // No read: even the reserved DNS name must never be resolved here.
    }

    @Test void acceptsMaximumCanonicalUrlAndRejectsRawAndAsciiExpandedLengthOverflow() throws Exception {
        String prefix = "https://api.example.test/";
        ObjectNode frame = httpFrame();
        setUrl(frame, prefix + "a".repeat(HttpEndpointPolicy.MAX_URL_LENGTH - prefix.length()));
        assertEquals(HttpEndpointPolicy.MAX_URL_LENGTH, parse(frame).url.length());
        for (String url : List.of(prefix + "a".repeat(4097 - prefix.length()), prefix + "中".repeat(1000))) {
            reject(f -> putBothUrls(f, url));
        }
    }

    @Test void rejectsUnknownAndMissingFieldsAtEverySnapshotBoundary() {
        for (String path : List.of("/snapshot", "/snapshot/definition", "/snapshot/definition/nodes/0",
                "/snapshot/definition/nodes/1", "/snapshot/definition/nodes/2", "/snapshot/definition/nodes/0/config",
                "/snapshot/definition/nodes/1/config", "/snapshot/definition/nodes/2/config", "/snapshot/definition/edges/0",
                "/snapshot/definition/edges/1", "/snapshot/plan", "/snapshot/plan/source", "/snapshot/plan/source/fields/0",
                "/snapshot/plan/sink", "/snapshot/plan/sink/columns/0", "/snapshot/plan/mappings/0",
                "/snapshot/plan/budgets", "/snapshot/connections/0")) {
            reject(f -> object(f, path).put("unexpected", true));
        }
        for (String path : List.of("/snapshot", "/snapshot/definition", "/snapshot/definition/nodes/0",
                "/snapshot/definition/nodes/0/config", "/snapshot/definition/edges/0", "/snapshot/plan",
                "/snapshot/plan/source", "/snapshot/plan/source/fields/0", "/snapshot/plan/sink",
                "/snapshot/plan/sink/columns/0", "/snapshot/plan/mappings/0", "/snapshot/plan/budgets", "/snapshot/connections/0")) {
            ObjectNode original = object(httpFrame(), path);
            List<String> names = new ArrayList<>();
            original.fieldNames().forEachRemaining(names::add);
            for (String name : names) reject(f -> object(f, path).remove(name));
        }
        for (String key : List.of("origin", "policyId", "policyHash", "headers", "method", "pagination", "proxy", "tls", "authentication")) {
            reject(f -> object(f, "/snapshot/definition/nodes/0/config").put(key, "forbidden"));
            if (!List.of("origin", "policyId", "policyHash").contains(key)) {
                reject(f -> object(f, "/snapshot/plan/source").put(key, "forbidden"));
            }
        }
        assertProtocolError(() -> HttpSnapshotPlan.parse(null));
        assertProtocolError(() -> HttpSnapshotPlan.parse(WorkerJson.JSON.createArrayNode()));
    }

    @Test void rejectsEveryOtherCapabilityUnknownGraphAndDuplicateNodeOrEdgeIdentity() {
        for (String capability : List.of("jdbc-batch-v1", "file-jdbc-v1", "http-jdbc-v2", "unknown", "")) {
            reject(f -> object(f, "/snapshot").put("capabilityVersion", capability));
        }
        for (String kind : List.of("FILE_SOURCE", "JDBC_SOURCE", "HTTP_SINK", "UNKNOWN", "http_source")) {
            reject(f -> object(f, "/snapshot/definition/nodes/0").put("kind", kind));
        }
        List<Consumer<ObjectNode>> mutations = List.of(
                f -> object(f, "/snapshot").put("protocolVersion", 2),
                f -> object(f, "/snapshot").put("protocolVersion", "1"),
                f -> object(f, "/snapshot/definition").put("protocolVersion", 2),
                f -> object(f, "/snapshot/definition/nodes/0").put("id", "bad id"),
                f -> object(f, "/snapshot/definition/nodes/0").put("id", "map"),
                f -> object(f, "/snapshot/definition/nodes/1").put("kind", "HTTP_SOURCE"),
                f -> ((ArrayNode) f.at("/snapshot/definition/nodes")).remove(1),
                f -> ((ArrayNode) f.at("/snapshot/definition/nodes")).add(f.at("/snapshot/definition/nodes/0").deepCopy()),
                f -> ((ArrayNode) f.at("/snapshot/definition/edges")).remove(1),
                f -> ((ArrayNode) f.at("/snapshot/definition/edges")).add(f.at("/snapshot/definition/edges/0").deepCopy()),
                f -> object(f, "/snapshot/definition/edges/1").put("id", "e1"),
                f -> object(f, "/snapshot/definition/edges/0").put("id", "bad id"),
                f -> object(f, "/snapshot/definition/edges/0").put("sourcePort", "in"),
                f -> object(f, "/snapshot/definition/edges/0").put("targetPort", "out"),
                f -> object(f, "/snapshot/definition/edges/1").put("source", "write").put("target", "map"),
                f -> object(f, "/snapshot/definition/edges/1").put("source", "read").put("target", "map"),
                f -> object(f, "/snapshot/definition/edges/0").put("target", "write"),
                f -> object(f, "/snapshot/definition/edges/1").put("target", "missing"),
                f -> object(f, "/snapshot/plan/source").put("nodeId", "map"),
                f -> object(f, "/snapshot/plan/sink").put("nodeId", "map"));
        mutations.forEach(HttpSnapshotPlanTest::reject);
    }

    @Test void rejectsDefinitionFrozenSourceAndMappingDrift() {
        reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("url", URL + "?different=1"));
        reject(f -> object(f, "/snapshot/plan/source").put("url", URL + "?different=1"));
        reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("maxBytes", 2));
        reject(f -> object(f, "/snapshot/plan/source").put("maxBytes", 2));
        reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("format", "CSV"));
        reject(f -> object(f, "/snapshot/plan/source").put("format", "CSV"));
        reject(f -> object(f, "/snapshot/definition/nodes/0/config/fields/0").put("nullable", true));
        reject(f -> object(f, "/snapshot/plan/source/fields/0").put("nullable", true));
        reject(f -> object(f, "/snapshot/definition/nodes/2/config").put("dataSourceId", 3));
        reject(f -> object(f, "/snapshot/definition/nodes/2/config").put("table", "other"));
        reject(f -> object(f, "/snapshot/definition/nodes/2/config").put("schema", "other"));
        reject(f -> object(f, "/snapshot/plan/mappings/0").put("source", "id"));
        reject(f -> object(f, "/snapshot/definition/nodes/1/config/mappings/0").put("source", "id"));
        for (String value : List.of("csv", "JSON", "XML", "")) {
            reject(f -> {
                object(f, "/snapshot/definition/nodes/0/config").put("format", value);
                object(f, "/snapshot/plan/source").put("format", value);
            });
        }
    }

    @Test void maxBytesMustBeAnExactBoundedIntegerIndependentOfRecordLimits() throws Exception {
        for (long value : new long[]{1, RecordFileLimits.MAX_BYTES}) {
            ObjectNode frame = httpFrame();
            setMaxBytes(frame, value);
            assertEquals(value, parse(frame).maxBytes);
        }
        for (long value : new long[]{-1, 0, RecordFileLimits.MAX_BYTES + 1, Long.MAX_VALUE}) {
            reject(f -> setMaxBytes(f, value));
        }
        for (String path : List.of("/snapshot/definition/nodes/0/config", "/snapshot/plan/source")) {
            reject(f -> object(f, path).put("maxBytes", "1"));
            reject(f -> object(f, path).put("maxBytes", 1.0));
            reject(f -> object(f, path).putNull("maxBytes"));
        }
    }

    @Test void optionalMaxPagesIsFrozenAcrossDefinitionAndRuntimePlan() throws Exception {
        ObjectNode frame = httpFrame();
        object(frame, "/snapshot/definition/nodes/0/config").put("maxPages", 3);
        object(frame, "/snapshot/plan/source").put("maxPages", 3);
        assertEquals(3, parse(frame).maxPages);
        reject(f -> object(f, "/snapshot/plan/source").put("maxPages", 4));
        reject(f -> object(f, "/snapshot/definition/nodes/0/config").put("maxPages", 4));
        for (long value : new long[]{0, 101, Long.MAX_VALUE}) {
            reject(f -> {
                object(f, "/snapshot/definition/nodes/0/config").put("maxPages", value);
                object(f, "/snapshot/plan/source").put("maxPages", value);
            });
        }
        reject(f -> {
            object(f, "/snapshot/definition/nodes/0/config").put("maxPages", "3");
            object(f, "/snapshot/plan/source").put("maxPages", "3");
        });
    }

    @Test void urlAndFrozenPolicyFailuresOnlyExposeTheProtocolError() {
        for (String url : List.of("", "file:///etc/passwd", "ftp://api.example.test/rows", "https:api.example.test/rows",
                "https://private-user:SYNTHETIC_SECRET@api.example.test/rows", "https://api.example.test/rows#secret",
                "https://localhost/rows", "https://api.example.test:0443/rows", "https://api.example.test:0/rows",
                "https://例子.example/rows", "http://127.0.0.1/rows", "http://10.0.0.1/rows",
                "http://169.254.169.254/rows", "https://[::1]/rows", "https://[fc00::1]/rows",
                "https://api.example.test/\nSYNTHETIC_SECRET")) {
            reject(f -> putBothUrls(f, url));
        }
        for (String id : List.of("", "http-public-v2", "file-public-v1")) {
            reject(f -> object(f, "/snapshot/plan/source").put("policyId", id));
        }
        for (String hash : List.of("A".repeat(64), "g".repeat(64), "0".repeat(63), "0".repeat(65), "")) {
            reject(f -> object(f, "/snapshot/plan/source").put("policyHash", hash));
        }
        reject(f -> object(f, "/snapshot/plan/source").putNull("policyHash"));
    }

    @Test void policyIsBoundToTheFrozenIdHashAndCurrentOriginSetIncludingRevocation() throws Exception {
        ObjectNode frame = httpFrame();
        HttpSnapshotPlan plan = parse(frame);
        assertNotNull(plan.policy(frame.get("http")));
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                f -> object(f, "/http").put("policyId", "http-public-v2"),
                f -> object(f, "/http").put("policyHash", "0".repeat(64)),
                f -> object(f, "/http").put("policyHash", "A".repeat(64)),
                f -> object(f, "/http").put("allowedOrigins", ORIGIN),
                f -> object(f, "/http").putNull("allowedOrigins"),
                f -> object(f, "/http").putArray("allowedOrigins").add("https://revoked.example.test/"),
                f -> object(f, "/http").putArray("allowedOrigins").add(ORIGIN).add("https://z.example.test/"))) {
            rejectPolicy(mutation);
        }
        // Even a self-consistent replacement hash cannot admit a source whose origin was revoked.
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode().add("https://revoked.example.test/")));
        rejectPolicy(f -> object(f, "/http").put("unexpected", "SYNTHETIC_SECRET"));
        for (String key : List.of("policyId", "policyHash", "allowedOrigins")) {
            rejectPolicy(f -> object(f, "/http").remove(key));
        }
        assertProtocolError(() -> plan.policy(null));
        assertProtocolError(() -> plan.policy(WorkerJson.JSON.createArrayNode()));
    }

    @Test void acceptsOneToThirtyTwoStrictlySortedCanonicalOriginsWithoutAuthorizingDnsNames() throws Exception {
        ObjectNode frame = httpFrame();
        List<String> values = new ArrayList<>();
        values.add(ORIGIN);
        for (int i = 0; i < 31; i++) values.add("https://origin" + i + ".example.invalid/");
        Collections.sort(values);
        ArrayNode origins = WorkerJson.JSON.createArrayNode();
        values.forEach(origins::add);
        bindOrigins(frame, origins);
        HttpEndpointPolicy policy = parse(frame).policy(frame.get("http"));
        HttpEndpointPolicy.PolicyException denied = assertThrows(HttpEndpointPolicy.PolicyException.class,
                () -> policy.authorize("https://not-allowed.example.invalid/rows"));
        assertEquals(HttpEndpointPolicy.Code.ORIGIN_NOT_ALLOWED, denied.code());
        ObjectNode literal = httpFrame();
        setUrl(literal, "HTTPS://8.8.8.8:443/rows");
        HttpSnapshotPlan plan = parse(literal);
        HttpEndpointPolicy.ValidatedTarget target = plan.policy(literal.get("http")).authorize(plan.url);
        assertEquals("8.8.8.8", target.host()); // Numeric literal authorization never performs DNS or HTTP.
        assertEquals(1, target.pinnedAddresses().size());
    }

    @Test void rejectsUnsortedDuplicateEmptyOversizedOrNonTextOriginSetsEvenWithMatchingHashes() {
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode()));
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode().add(ORIGIN).add(ORIGIN)));
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode().add("https://z.example.test/").add(ORIGIN)));
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode().add(ORIGIN).add(3)));
        rejectPolicy(f -> bindOrigins(f, WorkerJson.JSON.createArrayNode().add(ORIGIN).addNull()));
        rejectPolicy(f -> {
            ArrayNode values = WorkerJson.JSON.createArrayNode().add(ORIGIN);
            for (int i = 0; i < 32; i++) values.add("https://z" + i + ".example.test/");
            bindOrigins(f, values);
        });
    }

    @Test void rejectsNonCanonicalPrivateAndOverrideOriginsBeforeReturningPolicy() {
        for (String origin : List.of("https://api.example.test", "HTTPS://API.EXAMPLE.TEST/", "https://api.example.test:443/",
                URL, ORIGIN + "?token=SYNTHETIC_SECRET", ORIGIN + "#fragment", "https://user:secret@api.example.test/",
                "http://127.0.0.1/", "http://10.0.0.1/", "http://169.254.169.254/", "https://[::1]/", "https://[fc00::1]/",
                "https://例子.example/", "ftp://api.example.test/", "", ORIGIN + "x".repeat(4096))) {
            rejectPolicy(f -> {
                ArrayNode values = WorkerJson.JSON.createArrayNode();
                List<String> sorted = new ArrayList<>(List.of(ORIGIN, origin));
                Collections.sort(sorted);
                sorted.forEach(values::add);
                bindOrigins(f, values);
            });
        }
        for (String key : List.of("headers", "method", "proxy", "tls", "authentication", "pagination")) {
            rejectPolicy(f -> object(f, "/http").put(key, "forbidden"));
        }
    }

    @Test void validatesAllNineTypesAndAllFieldCountsThroughSharedDeclarations() throws Exception {
        for (String type : List.of("BOOLEAN", "INT64", "DECIMAL", "STRING", "BINARY", "DATE", "TIME", "LOCAL_DATETIME", "INSTANT")) {
            ObjectNode frame = httpFrame();
            ArrayNode fields = defaultFields();
            ObjectNode extra = field(type).put("nullable", true);
            if (type.equals("DECIMAL")) extra.put("precision", 1000).put("scale", 1000);
            if (List.of("STRING", "BINARY").contains(type)) extra.put("maxLength", 1_048_576);
            if (List.of("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) extra.put("fractionalSecondPrecision", 9);
            fields.add(extra);
            setFields(frame, fields);
            assertEquals(3, parse(frame).schema.size());
            String bound = extra.has("maxLength") ? "maxLength" : extra.has("fractionalSecondPrecision") ? "fractionalSecondPrecision" : null;
            if (bound != null) {
                for (int value : new int[]{-1, bound.equals("maxLength") ? 1_048_577 : 10}) {
                    ObjectNode invalid = frame.deepCopy();
                    mutateField(invalid, 2, f -> f.put(bound, value));
                    assertProtocolError(() -> parse(invalid));
                }
                ObjectNode missing = frame.deepCopy();
                mutateField(missing, 2, f -> f.remove(bound));
                assertProtocolError(() -> parse(missing));
                ObjectNode coerced = frame.deepCopy();
                mutateField(coerced, 2, f -> f.put(bound, "1"));
                assertProtocolError(() -> parse(coerced));
            }
        }
        ObjectNode maximum = httpFrame();
        ArrayNode fields = defaultFields();
        for (int i = 2; i < 256; i++) fields.addObject().put("name", "extra" + i).put("type", "BOOLEAN").put("nullable", true);
        setFields(maximum, fields);
        assertEquals(256, parse(maximum).schema.size());
        fields.addObject().put("name", "tooMany").put("type", "BOOLEAN").put("nullable", true);
        setFields(maximum, fields);
        assertProtocolError(() -> parse(maximum));
        reject(f -> setFields(f, WorkerJson.JSON.createArrayNode()));
    }

    @Test void rejectsDuplicateInvalidOrCoercedFieldMetadataWithoutLeakingFieldNames() {
        for (String name : List.of("", "\n", "a\u0000b", "x\ud800", "x😀", "x".repeat(129))) {
            reject(f -> mutateField(f, 0, field -> field.put("name", name)));
        }
        reject(f -> mutateField(f, 1, field -> field.put("name", "id")));
        reject(f -> mutateField(f, 0, field -> field.put("type", "FLOAT64")));
        reject(f -> mutateField(f, 0, field -> field.put("nullable", "false")));
        reject(f -> mutateField(f, 1, field -> field.put("precision", 0)));
        reject(f -> mutateField(f, 1, field -> field.put("precision", 1001)));
        reject(f -> mutateField(f, 1, field -> field.put("scale", -1)));
        reject(f -> mutateField(f, 1, field -> field.put("scale", 31)));
        reject(f -> mutateField(f, 1, field -> field.put("scale", 1.0)));
        reject(f -> mutateField(f, 1, field -> field.put("maxLength", 1)));
        for (String type : List.of("BOOLEAN", "INT64", "DATE")) {
            for (String key : List.of("precision", "scale", "maxLength", "fractionalSecondPrecision")) {
                reject(f -> mutateField(f, 0, field -> field.put("type", type).put(key, 1)));
            }
        }
        reject(f -> {
            ArrayNode fields = defaultFields();
            fields.add(field("STRING").put("maxLength", 0));
            setFields(f, fields);
        });
    }

    @Test void sharedMappingsProtectPrimaryKeysRequiredColumnsUnsignedGeneratedAndNarrowing() throws Exception {
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("sqlType", Types.INTEGER).put("typeName", "int4").put("precision", 10));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("unsigned", true).put("typeName", "BIGINT UNSIGNED"));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("generated", true));
        reject(f -> object(f, "/snapshot/plan/sink/columns/0").put("type", "UNSUPPORTED"));
        reject(f -> mutateField(f, 0, field -> field.put("nullable", true)));
        reject(f -> object(f, "/snapshot/plan/sink/columns/1").put("scale", 7));
        reject(f -> object(f, "/snapshot/plan/sink/columns/1").put("precision", 31));
        reject(f -> mutateMappings(f, mappings -> mappings.remove(1)));
        reject(f -> mutateMappings(f, mappings -> ((ObjectNode) mappings.get(1)).put("source", "missing")));
        reject(f -> mutateMappings(f, mappings -> ((ObjectNode) mappings.get(1)).put("target", "missing")));
        reject(f -> mutateMappings(f, mappings -> mappings.add(mappings.get(0).deepCopy())));
        reject(f -> ((ArrayNode) f.at("/snapshot/plan/sink/primaryKeys")).removeAll());
        reject(f -> ((ArrayNode) f.at("/snapshot/plan/sink/primaryKeys")).add("missing"));
        for (String exception : List.of("defaultPresent", "autoIncrement", "generated")) {
            ObjectNode frame = httpFrame();
            ObjectNode required = column((ArrayNode) frame.at("/snapshot/plan/sink/columns"), "required", Types.BIGINT, "int8", 19, 0, false, "INT64");
            assertProtocolError(() -> parse(frame));
            required.put(exception, true);
            assertNotNull(parse(frame));
            object(frame, "/snapshot/plan/sink/columns/0").put(exception, true);
            mutateMappings(frame, mappings -> mappings.remove(1));
            assertProtocolError(() -> parse(frame));
        }
    }

    @Test void sharedTypeBoundsMatchMysqlAndPostgresqlMetadataWithoutRounding() throws Exception {
        for (boolean mysql : new boolean[]{false, true}) {
            for (String type : List.of("BOOLEAN", "DATE", "STRING", "BINARY", "TIME", "LOCAL_DATETIME", "INSTANT")) {
                ObjectNode frame = typedFrame(type, mysql);
                HttpSnapshotPlan plan = parse(frame);
                assertEquals(mysql ? JdbcDialect.MYSQL8 : JdbcDialect.POSTGRESQL16, plan.sink.jdbc.dialect());
                if (type.equals("BOOLEAN")) object(frame, "/snapshot/plan/sink/columns/1").put("precision", 2);
                else if (type.equals("DATE")) {
                    if (mysql) object(frame, "/snapshot/plan/sink/columns/1").put("typeName", "year");
                    else object(frame, "/snapshot/plan/sink/columns/1").put("sqlType", Types.TIMESTAMP);
                } else mutateField(frame, 1, field -> field.put(List.of("STRING", "BINARY").contains(type) ? "maxLength" : "fractionalSecondPrecision", 7));
                assertProtocolError(() -> parse(frame));
            }
        }
    }

    @Test void budgetsRemainExactBoundedAndBoundToTheSinkDefinition() throws Exception {
        for (String key : List.of("dataSourceId", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes")) {
            reject(f -> object(f, "/snapshot/plan/budgets").put(key, 0));
            reject(f -> object(f, "/snapshot/plan/budgets").put(key, "1"));
            reject(f -> object(f, "/snapshot/plan/budgets").put(key, 1.0));
            reject(f -> object(f, "/snapshot/plan/budgets").remove(key));
        }
        String[] keys = {"batchSize", "maxRows", "timeoutSeconds", "maxValueBytes"};
        long[] minima = {1, 1, 1, 1024};
        long[] maxima = {500, 100_000, 600, 1_048_576};
        for (int i = 0; i < keys.length; i++) {
            String key = keys[i];
            long maximum = maxima[i];
            reject(f -> setBudget(f, key, maximum + 1));
            reject(f -> object(f, "/snapshot/definition/nodes/2/config").put(key, "1"));
            for (long value : new long[]{minima[i], maximum}) {
                ObjectNode frame = httpFrame();
                setBudget(frame, key, value);
                assertNotNull(parse(frame));
            }
        }
        reject(f -> object(f, "/snapshot/plan/budgets").put("batchSize", 199));
        reject(f -> object(f, "/snapshot/plan/budgets").put("dataSourceId", 3));
        reject(f -> object(f, "/snapshot/plan/budgets").put("schema", "elsewhere"));
        reject(f -> object(f, "/snapshot/plan/budgets").put("table", "elsewhere"));
        reject(f -> object(f, "/snapshot/plan/budgets").put("writeMode", "UPSERT"));
        reject(f -> object(f, "/snapshot/definition/nodes/2/config").put("maxRows", 99));
        ObjectNode defaults = httpFrame();
        object(defaults, "/snapshot/definition/nodes/2/config").remove(List.of("writeMode", "batchSize", "maxRows", "timeoutSeconds", "maxValueBytes"));
        assertEquals(300, parse(defaults).records.budgets().timeoutSeconds());
    }

    @Test void connectionsAndTargetKeysContainExactlyTheFrozenSink() {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                f -> object(f, "/snapshot/connections/0").put("id", 1),
                f -> object(f, "/snapshot/connections/0").put("credentialRef", "datasource:1"),
                f -> object(f, "/snapshot/connections/0").put("configurationHash", "0".repeat(64)),
                f -> ((ArrayNode) f.at("/snapshot/connections")).add(f.at("/snapshot/connections/0").deepCopy()),
                f -> ((ArrayNode) f.at("/snapshot/connections")).removeAll(),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0, WorkerJson.JSON.getNodeFactory().textNode("0".repeat(64))),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).set(0, WorkerJson.JSON.getNodeFactory().numberNode(2)),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).add("0".repeat(64)),
                f -> ((ArrayNode) f.at("/snapshot/targetKeys")).removeAll())) reject(mutation);
    }

    @Test void checkedRowsEnforceUnicodeCodePointsAndDecodedBytesBeforeCallingConsumer() throws Exception {
        ObjectNode text = field("STRING").put("maxLength", 1);
        assertEquals("😀", readExtra(text, "😀").get(0).get("extra"));
        assertFieldFailure(() -> readExtra(text, "😀a"));
        assertFieldFailure(() -> readExtra(text, "ab"));
        ObjectNode binary = field("BINARY").put("maxLength", 1);
        assertArrayEquals(new byte[]{1}, (byte[]) readExtra(binary, new byte[]{1}).get(0).get("extra"));
        assertFieldFailure(() -> readExtra(binary, new byte[]{1, 2}));
        HttpSnapshotPlan plan = planWithExtra(text);
        AtomicInteger accepted = new AtomicInteger();
        try (RecordSource source = checkedSource(plan, memory(List.of(row(plan, "ab")), null))) {
            assertFieldFailure(() -> source.read(value -> accepted.incrementAndGet()));
        }
        assertEquals(0, accepted.get());
    }

    @Test void checkedRowsPreserveExactTemporalPrecisionForEveryTemporalType() throws Exception {
        for (String type : List.of("TIME", "LOCAL_DATETIME", "INSTANT")) {
            Object exact = temporal(type, 123_000_000);
            Object excess = temporal(type, 123_000_001);
            ObjectNode spec = field(type).put("fractionalSecondPrecision", 3);
            assertEquals(exact, readExtra(spec, exact).get(0).get("extra"));
            assertFieldFailure(() -> readExtra(spec, excess));
            spec.put("fractionalSecondPrecision", 0);
            assertEquals(1, readExtra(spec, temporal(type, 0)).size());
            assertFieldFailure(() -> readExtra(spec, temporal(type, 1)));
            spec.put("fractionalSecondPrecision", 9);
            assertEquals(1, readExtra(spec, temporal(type, 123_456_789)).size());
        }
    }

    @Test void checkedSourceRejectsMissingOrMismatchedRowsAndPreservesConsumerReadAndCloseFailures() throws Exception {
        HttpSnapshotPlan plan = parse(httpFrame());
        for (List<TypedRecord> rows : List.of(Collections.<TypedRecord>singletonList(null),
                List.of(new TypedRecord(new RecordSchema(List.of()), List.of())))) {
            try (RecordSource source = checkedSource(plan, memory(rows, null))) {
                assertFieldFailure(() -> source.read(row -> fail("Invalid row must not reach consumer")));
            }
        }
        IOException consumerFailure = new IOException("consumer-marker");
        TypedRecord row = new TypedRecord(plan.schema, List.of(1L, new BigDecimal("1.2300")));
        try (RecordSource source = checkedSource(plan, memory(List.of(row), null))) {
            assertSame(consumerFailure, assertThrows(IOException.class, () -> source.read(value -> { throw consumerFailure; })));
        }
        IOException readFailure = new IOException("read-marker");
        IOException closeFailure = new IOException("close-marker");
        AtomicInteger closes = new AtomicInteger();
        RecordSource delegate = new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception { throw readFailure; }
            @Override public void close() throws Exception { closes.incrementAndGet(); throw closeFailure; }
        };
        RecordSource source = checkedSource(plan, delegate);
        assertSame(readFailure, assertThrows(IOException.class, () -> source.read(value -> fail("Read failed"))));
        assertSame(closeFailure, assertThrows(IOException.class, source::close));
        assertSame(closeFailure, assertThrows(IOException.class, source::close));
        assertEquals(2, closes.get());
    }

    @Test void toleratesDataSourceRefSinkBindingAndMirroredBudgets() throws Exception {
        ObjectNode base = httpFrame();
        String sink = bindingConfig(base, "write");

        HttpSnapshotPlan plan = parse(refBindings(base, sink, PLAN_BUDGETS));
        assertEquals(2L, plan.sink.connectionId);
        assertEquals(10_000, plan.records.budgets().maxRows());
        assertNotNull(parse(httpFrame())); // Legacy ID-only frame stays unchanged.

        for (Consumer<ObjectNode> change : refBindingRejections(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(httpFrame(), sink, PLAN_BUDGETS);
            change.accept(frame);
            assertThrows(IOException.class, () -> parse(rehash(frame)));
        }
        for (String pointer : List.of(sink, PLAN_BUDGETS)) {
            ObjectNode frame = refBindings(httpFrame(), sink, PLAN_BUDGETS);
            unknownBindingKey(pointer).accept(frame);
            assertThrows(IOException.class, () -> parse(rehash(frame)), pointer);
        }
    }

    private static ObjectNode httpFrame() {
        ObjectNode frame = start();
        ObjectNode snapshot = object(frame, "/snapshot").put("capabilityVersion", "http-jdbc-v1");
        object(frame, "/snapshot/definition/nodes/0").put("kind", "HTTP_SOURCE");
        ObjectNode config = object(frame, "/snapshot/definition/nodes/0").putObject("config")
                .put("url", URL).put("format", "JSON_ARRAY").put("maxBytes", RecordFileLimits.MAX_BYTES);
        config.set("fields", defaultFields());
        ObjectNode source = object(frame, "/snapshot/plan").putObject("source")
                .put("nodeId", "read").put("url", URL).put("origin", ORIGIN).put("policyId", "http-public-v1")
                .put("format", "JSON_ARRAY").put("maxBytes", RecordFileLimits.MAX_BYTES);
        source.set("fields", defaultFields());
        ((ArrayNode) snapshot.get("connections")).remove(0);
        ((ArrayNode) frame.get("connections")).remove(0);
        bindOrigins(frame, WorkerJson.JSON.createArrayNode().add(ORIGIN));
        return rehash(frame);
    }

    private static HttpSnapshotPlan parse(ObjectNode frame) throws IOException { return HttpSnapshotPlan.parse(frame.get("snapshot")); }

    private static void setUrl(ObjectNode frame, String raw) {
        String url = HttpEndpointPolicy.canonicalUrl(raw);
        String origin = HttpEndpointPolicy.canonicalOrigin(url);
        object(frame, "/snapshot/definition/nodes/0/config").put("url", raw);
        object(frame, "/snapshot/plan/source").put("url", url).put("origin", origin);
        bindOrigins(frame, WorkerJson.JSON.createArrayNode().add(origin));
    }

    private static void putBothUrls(ObjectNode frame, String value) {
        object(frame, "/snapshot/definition/nodes/0/config").put("url", value);
        object(frame, "/snapshot/plan/source").put("url", value);
    }

    private static void setMaxBytes(ObjectNode frame, long value) {
        object(frame, "/snapshot/definition/nodes/0/config").put("maxBytes", value);
        object(frame, "/snapshot/plan/source").put("maxBytes", value);
    }

    private static void setBudget(ObjectNode frame, String key, long value) {
        object(frame, "/snapshot/definition/nodes/2/config").put(key, value);
        object(frame, "/snapshot/plan/budgets").put(key, value);
    }

    private static void bindOrigins(ObjectNode frame, ArrayNode origins) {
        String hash = WorkerJson.snapshotHash(origins);
        ObjectNode http = frame.putObject("http").put("policyId", "http-public-v1").put("policyHash", hash);
        http.set("allowedOrigins", origins.deepCopy());
        object(frame, "/snapshot/plan/source").put("policyHash", hash);
    }

    private static void setFields(ObjectNode frame, ArrayNode fields) {
        object(frame, "/snapshot/definition/nodes/0/config").set("fields", fields.deepCopy());
        object(frame, "/snapshot/plan/source").set("fields", fields.deepCopy());
    }

    private static ObjectNode typedFrame(String type, boolean mysql) {
        ObjectNode frame = httpFrame();
        ObjectNode sink = frozen(mysql, "write", 2, "warehouse", mysql ? "" : "public", "output_rows", mysql ? MYSQL_ID : PG_ID);
        ArrayNode columns = (ArrayNode) sink.get("columns");
        column(columns, "row_id", Types.BIGINT, "BIGINT", 19, 0, false, "INT64");
        int sql = switch (type) { case "BOOLEAN" -> Types.BOOLEAN; case "DATE" -> Types.DATE; case "STRING" -> Types.VARCHAR; case "BINARY" -> Types.VARBINARY; case "TIME" -> Types.TIME; default -> Types.TIMESTAMP; };
        String typeName = switch (type) { case "BOOLEAN" -> "bool"; case "DATE" -> "date"; case "STRING" -> "varchar"; case "BINARY" -> "bytea"; case "TIME" -> "time"; case "LOCAL_DATETIME" -> mysql ? "datetime" : "timestamp"; default -> mysql ? "timestamp" : "timestamptz"; };
        int precision = type.equals("BOOLEAN") ? 1 : type.equals("DATE") ? 10 : List.of("STRING", "BINARY").contains(type) ? 6 : mysql ? (type.equals("TIME") ? 8 : 19) + 1 + 6 : 35;
        int scale = mysql || List.of("BOOLEAN", "DATE", "STRING", "BINARY").contains(type) ? 0 : 6;
        column(columns, "total", sql, typeName, precision, scale, false, type);
        sink.withArray("primaryKeys").add("row_id");
        object(frame, "/snapshot/plan").set("sink", sink);
        object(frame, "/snapshot/definition/nodes/2/config").put("schema", mysql ? "warehouse" : "public");
        object(frame, "/snapshot/plan/budgets").put("schema", mysql ? "warehouse" : "public");
        ((ArrayNode) frame.at("/snapshot/targetKeys")).set(0, sink.get("tableIdentity"));
        mutateField(frame, 1, field -> {
            field.removeAll();
            field.put("name", "amount").put("type", type).put("nullable", false);
            if (List.of("STRING", "BINARY").contains(type)) field.put("maxLength", 6);
            if (List.of("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) field.put("fractionalSecondPrecision", 6);
        });
        return frame;
    }

    private static ObjectNode field(String type) {
        return WorkerJson.JSON.createObjectNode().put("name", "extra").put("type", type).put("nullable", false);
    }

    private static HttpSnapshotPlan planWithExtra(ObjectNode field) throws IOException {
        ObjectNode frame = httpFrame();
        ArrayNode fields = defaultFields();
        fields.add(field.deepCopy());
        setFields(frame, fields);
        return parse(frame);
    }

    private static TypedRecord row(HttpSnapshotPlan plan, Object extra) {
        return new TypedRecord(plan.schema, List.of(1L, new BigDecimal("1.2300"), extra));
    }

    private static List<TypedRecord> readExtra(ObjectNode field, Object extra) throws Exception {
        HttpSnapshotPlan plan = planWithExtra(field);
        List<TypedRecord> rows = new ArrayList<>();
        try (RecordSource source = checkedSource(plan, memory(List.of(row(plan, extra)), null))) { source.read(rows::add); }
        return rows;
    }

    private static Object temporal(String type, int nanos) {
        return switch (type) {
            case "TIME" -> LocalTime.of(12, 34, 56, nanos);
            case "LOCAL_DATETIME" -> LocalDateTime.of(2026, 1, 2, 12, 34, 56, nanos);
            case "INSTANT" -> Instant.parse("2026-01-02T12:34:56Z").plusNanos(nanos);
            default -> throw new AssertionError("Unexpected temporal type");
        };
    }

    /** Exercises the real row wrapper with a memory stream, never an HTTP transport or DNS override. */
    private static RecordSource checkedSource(HttpSnapshotPlan plan, RecordSource delegate) throws Exception {
        Method method = HttpSnapshotPlan.class.getDeclaredMethod("checkedSource", RecordSource.class);
        method.setAccessible(true);
        return (RecordSource) method.invoke(plan, delegate);
    }

    private static RecordSource memory(List<TypedRecord> rows, IOException closeFailure) {
        return new RecordSource() {
            @Override public void read(RowConsumer consumer) throws Exception { for (TypedRecord row : rows) consumer.accept(row); }
            @Override public void close() throws Exception { if (closeFailure != null) throw closeFailure; }
        };
    }

    private static ExecutionHooks countingHooks(AtomicInteger calls) {
        return new ExecutionHooks() {
            @Override public void checkMayWrite() { calls.incrementAndGet(); }
            @Override public CommitDecision beforeCommit() { calls.incrementAndGet(); return CommitDecision.ACKNOWLEDGED; }
            @Override public void afterCommit() { calls.incrementAndGet(); }
            @Override public void afterRollback() { calls.incrementAndGet(); }
            @Override public void outcomeUnknown() { calls.incrementAndGet(); }
        };
    }

    private static ObjectNode object(ObjectNode frame, String path) { return (ObjectNode) frame.at(path); }

    private static void reject(Consumer<ObjectNode> mutation) {
        ObjectNode frame = httpFrame();
        mutation.accept(frame);
        assertProtocolError(() -> parse(frame));
    }

    private static void rejectPolicy(Consumer<ObjectNode> mutation) {
        ObjectNode frame = httpFrame();
        mutation.accept(frame);
        assertProtocolError(() -> parse(frame).policy(frame.get("http")));
    }

    private static void assertProtocolError(Executable action) {
        IOException failure = assertThrows(IOException.class, action);
        assertEquals("WORKER_PROTOCOL_ERROR", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static void assertFieldFailure(Executable action) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, action);
        assertEquals("HTTP_FIELD_LIMIT", failure.getMessage());
        assertNull(failure.getCause());
    }
}
