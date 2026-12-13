package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EtlEnvironmentBindingTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void describesRefAndIdEntriesFromTheFrozenPlanOnly() {
        ObjectNode definition = json.createObjectNode().put("protocolVersion", 1);
        definition.putArray("nodes")
                .addObject().put("id", "source").put("kind", "JDBC_SOURCE")
                .set("config", json.createObjectNode().put("dataSourceRef", "main"));
        definition.withArray("nodes").addObject().put("id", "sink").put("kind", "JDBC_SINK")
                .set("config", json.createObjectNode().put("dataSourceId", 9L));
        ObjectNode snapshot = json.createObjectNode();
        ObjectNode plan = snapshot.putObject("plan");
        plan.set("source", table("source", 5L, "a"));
        plan.set("sink", table("sink", 9L, "b"));

        ObjectNode binding = EtlEnvironmentBinding.describe(definition, snapshot, new EtlEnvironment("dev", "Development"));
        assertEquals(2, binding.path("entries").size());
        assertEquals("sink", binding.path("entries").get(0).path("nodeId").asText());
        assertEquals("ID", binding.path("entries").get(0).path("mode").asText());
        assertFalse(binding.path("entries").get(0).has("ref"));
        assertEquals("source", binding.path("entries").get(1).path("nodeId").asText());
        assertEquals("REF", binding.path("entries").get(1).path("mode").asText());
        assertEquals("main", binding.path("entries").get(1).path("ref").asText());
        assertEquals(5L, binding.path("entries").get(1).path("connectionId").asLong());
        assertEquals(repeat('a'), binding.path("entries").get(1).path("configurationHash").asText());
        String hash = EtlEnvironmentBinding.hash(binding);
        assertEquals(hash, EtlEnvironmentBinding.hash((ObjectNode) binding.deepCopy()));
    }

    @Test
    void resolverRejectsMissingAndAmbiguousNames() {
        DataSourceMapper mapper = mock(DataSourceMapper.class);
        when(mapper.selectActiveByName("missing")).thenReturn(Collections.emptyList());
        EtlFlowException missing = assertThrows(EtlFlowException.class,
                () -> EtlEnvironmentBinding.resolve(mapper, "missing"));
        assertEquals("ETL_ENVIRONMENT_BINDING_MISSING", missing.getCode());
        assertEquals(422, missing.getStatus());

        DataSource source = new DataSource();
        source.setId(1L);
        when(mapper.selectActiveByName("duplicate")).thenReturn(Arrays.asList(source, source));
        EtlFlowException ambiguous = assertThrows(EtlFlowException.class,
                () -> EtlEnvironmentBinding.resolve(mapper, "duplicate"));
        assertEquals("ETL_ENVIRONMENT_BINDING_AMBIGUOUS", ambiguous.getCode());
        assertEquals(409, ambiguous.getStatus());
    }

    @Test
    void requireRefRejectsBlankAndControlCharacters() {
        assertEquals("main", EtlEnvironmentBinding.requireRef("main"));
        for (String invalid : new String[]{"", " ", "a\nb"}) {
            EtlFlowException failure = assertThrows(EtlFlowException.class,
                    () -> EtlEnvironmentBinding.requireRef(invalid));
            assertEquals("ETL_ENVIRONMENT_BINDING_MISSING", failure.getCode());
        }
    }

    private ObjectNode table(String nodeId, long connectionId, String hashCharacter) {
        return json.createObjectNode().put("nodeId", nodeId).put("connectionId", connectionId)
                .put("configurationHash", repeat(hashCharacter.charAt(0)))
                .put("tableIdentity", repeat('c')).put("serverIdentity", repeat('d'));
    }

    private static String repeat(char value) {
        char[] text = new char[64];
        Arrays.fill(text, value);
        return new String(text);
    }
}