package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Mirrors flowLifecycle.spec.js compareFlowDefinitions semantics exactly. */
class EtlPromotionDiffTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    @Test
    void ignoresObjectKeyOrderWithoutReportingChanges() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(
                JSON.readTree("{\"a\":1,\"b\":2}"), JSON.readTree("{\"b\":2,\"a\":1}"), 200);
        assertEquals(true, result.get("identical"));
        assertEquals(0, changes(result).size());
        assertFalse((Boolean) result.get("truncated"));
    }

    @Test
    void preservesExactLargeIntegersWithoutDoubleConversion() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(
                JSON.readTree("{\"id\":9223372036854775807}"),
                JSON.readTree("{\"id\":9223372036854775806}"), 200);
        assertEquals(false, result.get("identical"));
        List<Map<String, Object>> changes = changes(result);
        assertEquals(1, changes.size());
        assertEquals("/id", changes.get(0).get("path"));
        assertEquals("9223372036854775807", changes.get(0).get("before"));
        assertEquals("9223372036854775806", changes.get(0).get("after"));
    }

    @Test
    void escapesJsonPointerAndDistinguishesNullFromMissing() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(
                JSON.readTree("{\"a/b\":{\"~x\":null}}"), JSON.readTree("{\"a/b\":{}}"), 200);
        List<Map<String, Object>> changes = changes(result);
        assertEquals(1, changes.size());
        assertEquals("/a~1b/~0x", changes.get(0).get("path"));
        assertEquals("null", changes.get(0).get("before"));
        assertEquals("\u2205", changes.get(0).get("after"));
    }

    @Test
    void boundsOutputAtLimitAndMarksTruncated() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(
                JSON.readTree("[1,2]"), JSON.readTree("[1,3,4]"), 1);
        assertTrue((Boolean) result.get("truncated"));
        assertEquals(false, result.get("identical"));
        List<Map<String, Object>> changes = changes(result);
        assertEquals(1, changes.size());
        assertEquals("/1", changes.get(0).get("path"));
        assertEquals("2", changes.get(0).get("before"));
        assertEquals("3", changes.get(0).get("after"));

        Map<String, Object> single = EtlPromotionDiff.compare(
                JSON.readTree("{\"a\":1}"), JSON.readTree("{\"a\":2}"), 1);
        assertFalse((Boolean) single.get("truncated"));
        assertEquals(1, changes(single).size());
    }

    @Test
    void reportsArrayToNullTypeChangeAtPropertyPath() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(
                JSON.readTree("{\"a\":[]}"), JSON.readTree("{\"a\":null}"), 200);
        List<Map<String, Object>> changes = changes(result);
        assertEquals(1, changes.size());
        assertEquals("/a", changes.get(0).get("path"));
        assertEquals("[]", changes.get(0).get("before"));
        assertEquals("null", changes.get(0).get("after"));
    }

    @Test
    void reportsRootScalarChangesWithRootSlashPath() throws Exception {
        Map<String, Object> result = EtlPromotionDiff.compare(JSON.readTree("1"), JSON.readTree("2"), 200);
        List<Map<String, Object>> changes = changes(result);
        assertEquals(1, changes.size());
        assertEquals("/", changes.get(0).get("path"));
        assertEquals("1", changes.get(0).get("before"));
        assertEquals("2", changes.get(0).get("after"));
    }

    @Test
    void comparesOwnPropertiesNamedLikeInheritedJavaScriptProperties() throws Exception {
        JsonNode named = JSON.readTree("{\"config\":{\"__proto__\":{},\"constructor\":null,\"toString\":0}}");
        Map<String, Object> added = EtlPromotionDiff.compare(JSON.readTree("{\"config\":{}}"), named, 200);
        List<Map<String, Object>> changes = changes(added);
        assertEquals(3, changes.size());
        assertEquals("/config/__proto__", changes.get(0).get("path"));
        assertEquals("\u2205", changes.get(0).get("before"));
        assertEquals("{}", changes.get(0).get("after"));
        assertEquals("/config/constructor", changes.get(1).get("path"));
        assertEquals("null", changes.get(1).get("after"));
        assertEquals("/config/toString", changes.get(2).get("path"));
        assertEquals("0", changes.get(2).get("after"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> changes(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("changes");
    }
}
