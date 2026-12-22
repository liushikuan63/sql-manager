package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.config.RuntimeExecutionGate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.Types;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.sqlmanager.service.etl.EtlFileOutputTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtlRejectNullableTemplateTest {
    private final RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
    private final ObjectNode sink = inspectedTarget();

    @Test void draftUsesDedicatedCapabilitiesWithoutAdmittingMalformedQuality() {
        EtlPreviewCompiler preview = new EtlPreviewCompiler(null, gate);
        ObjectNode graph = template();
        ObjectNode summary = preview.validateDraftSummary(graph);
        assertTrue(summary.path("valid").asBoolean(), summary.toString());
        assertEquals("file-jdbc-quality-reject-v1", summary.path("capability").textValue());
        assertEquals("CHAIN", summary.path("mode").textValue());
        assertEquals("file-output-v9-quality-reject-v1", preview.validateDraftSummary(
                EtlRejectSnapshotContractTest.definition()).path("capability").textValue());
        node(graph, "/nodes/1/config/quality").put("maxFailureRatioBps", 10001);
        assertFalse(preview.validateDraftSummary(graph).path("valid").asBoolean(true));
        assertThrows(EtlGraphContract.ContractException.class, () -> compiler().compile(graph));
    }

    @Test void publishReadBackAndDeriveKeepTheOriginalNullableRecordAndNonNullTarget() {
        ObjectNode graph = template();
        EtlJdbcCompiler publisher = compiler();
        ObjectNode preflight = publisher.compile(graph);
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:reject-nullable-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(db);
        EtlFlowStore store = new EtlFlowStore(new JdbcTemplate(db), new DataSourceTransactionManager(db), JSON);
        String flow = (String) store.create(7L, "nullable-create", "nullable", "", graph).get("id");
        String version = (String) store.publish(7L, flow, 1L, "nullable-publish", publisher::compile).get("id");
        ObjectNode stored = (ObjectNode) store.getVersion(flow, version).get("snapshot");
        assertEquals(hash(preflight), hash(stored));
        EtlRejectSnapshotContract.derive(stored, RUN, 1, hash(stored));
        for (String pointer : new String[]{"/definition/nodes/0/config/fields", "/plan/source/fields",
                "/plan/steps/0/inputFields", "/plan/steps/0/outputFields", "/plan/outputFields", "/plan/reject/recordFields"}) {
            assertEquals(template().at("/nodes/0/config/fields"), stored.at(pointer), pointer);
        }
        assertFalse(stored.at("/plan/sink/columns/0/nullable").asBoolean(true));
        assertEquals("quality_guard", stored.at("/plan/reject/nodeId").textValue());
        // An unfiltered raw/replay mapping must not inherit the primary branch's proof.
        assertEquals("ETL_MAPPING_NULLABILITY_MISMATCH", assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> EtlJdbcCompiler.validateRecordMappings(node(stored, "/plan/source"), node(stored, "/plan/sink"),
                        (ArrayNode) stored.at("/plan/mappings"))).getCode());
        for (String path : new String[]{"/definition/nodes/1/config/predicate", "/plan/steps/0/config/predicate"}) {
            node(stored, path).put("op", "IS_NULL");
        }
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlRejectSnapshotContract.derive(stored, RUN, 1, hash(stored)));
    }

    @ParameterizedTest @ValueSource(strings = {"IS_NULL", "GE", "OR", "NOT", "wrong-field", "other-required", "DROP", "WARN"})
    void rejectsUnprovenNullableMappings(String variant) {
        ObjectNode graph = template();
        ObjectNode predicate = node(graph, "/nodes/1/config/predicate");
        if ("wrong-field".equals(variant) || "other-required".equals(variant)) {
            node(graph, "/nodes/0/config").withArray("fields").addObject()
                    .put("name", "other").put("nullable", true).put("type", "INT64");
            sink.withArray("columns").add(node(sink, "/columns/0").deepCopy().put("name", "other"));
            if ("wrong-field".equals(variant)) predicate.put("field", "other");
        } else if ("OR".equals(variant)) {
            ArrayNode args = predicate.removeAll().put("op", "OR").putArray("args");
            args.addObject().put("op", "IS_NOT_NULL").put("field", "id");
            args.addObject().put("op", "IS_NULL").put("field", "id");
        } else if ("NOT".equals(variant)) {
            predicate.removeAll().put("op", "NOT").putObject("arg").put("op", "IS_NULL").put("field", "id");
        } else if ("DROP".equals(variant) || "WARN".equals(variant)) {
            node(graph, "/nodes/1/config/quality").put("action", variant);
        } else {
            predicate.put("op", variant);
            if ("GE".equals(variant)) predicate.put("value", 1);
        }
        assertEquals("ETL_MAPPING_NULLABILITY_MISMATCH", assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler().compile(graph)).getCode());
    }

    @Test void provenFieldIsStillCheckedForJdbcPrecision() {
        node(sink, "/columns/0").put("sqlType", Types.INTEGER).put("typeName", "int4").put("precision", 10);
        assertEquals("ETL_MAPPING_PRECISION_MISMATCH", assertThrows(EtlJdbcCompiler.CompilationException.class,
                () -> compiler().compile(template())).getCode());
    }

    private static ObjectNode template() {
        ObjectNode graph = EtlRejectSnapshotContractTest.definition();
        node(graph, "/nodes/0/config").put("format", "NDJSON");
        node(graph, "/nodes/0/config/fields/0").put("nullable", true);
        node(graph, "/nodes/1").put("id", "quality_guard");
        node(graph, "/nodes/1/config/quality").remove("maxFailures");
        node(graph, "/edges/0").put("target", "quality_guard");
        node(graph, "/edges/1").put("source", "quality_guard");
        node(graph, "/nodes/2").put("kind", "JDBC_SINK").putObject("config").put("dataSourceId", 2)
                .put("schema", "public").put("table", "accepted_rows").put("writeMode", "INSERT");
        return graph;
    }

    private EtlJdbcCompiler compiler() {
        EtlArtifactStore artifacts = mock(EtlArtifactStore.class);
        when(artifacts.storageIdentity()).thenReturn(repeat('d'));
        EtlFileStore files = mock(EtlFileStore.class);
        Map<String, Object> asset = new HashMap<>();
        asset.put("assetId", ASSET); asset.put("sizeBytes", 33L);
        asset.put("sha256", repeat('a')); asset.put("storageIdentity", repeat('c'));
        when(files.inspect(ASSET)).thenReturn(asset);
        return new EtlJdbcCompiler(null, null, gate, files, null, artifacts) {
            @Override ObjectNode inspect(JsonNode node, boolean target, Map<Long, String> references) {
                assertTrue(target);
                assertEquals("accepted_rows", node.at("/config/table").textValue());
                return sink.deepCopy();
            }
        };
    }

    private static ObjectNode inspectedTarget() {
        String server = repeat('e');
        ObjectNode table = JSON.createObjectNode().put("nodeId", "sink").put("connectionId", 2)
                .put("configurationHash", repeat('b')).put("dialect", "POSTGRESQL").put("catalog", "warehouse")
                .put("schema", "public").put("table", "accepted_rows").put("serverIdentity", server)
                .put("tableIdentity", EtlJdbcCompiler.hash("jdbc-target-v1\0" + server + "\0warehouse\0public\0accepted_rows"))
                .put("driverName", "PostgreSQL JDBC Driver").put("driverVersion", "42.7.1").put("serverMajorVersion", 16);
        table.putArray("columns").addObject().put("name", "id").put("sqlType", Types.BIGINT).put("typeName", "int8")
                .put("precision", 19).put("scale", 0).put("type", "INT64").put("nullable", false)
                .put("generated", false).put("unsigned", false).put("autoIncrement", false).put("defaultPresent", false);
        table.putArray("primaryKeys").add("id");
        return table;
    }

    private static ObjectNode node(ObjectNode root, String path) { return (ObjectNode) root.at(path); }
}
