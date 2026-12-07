package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.sqlmanager.service.etl.EtlFileOutputTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class EtlFileOutputContractTest {
    @Test void pureFileSnapshotHasEmptyConnectionsAndRecomputedPlan() throws Exception {
        ObjectNode snapshot = snapshot();
        EtlFileOutputContract.validateSnapshot(snapshot);
        assertEquals(0, snapshot.path("connections").size());
        assertEquals("key", snapshot.at("/plan/outputFields/0/name").textValue());
        assertEquals(10000, snapshot.at("/plan/budgets/maxRows").intValue());
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(new ObjectMapper()
                .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).readTree(snapshot.toString())));
    }

    @Test void jsonArrayHasItsOwnCapabilityButSharesTheOutputRootReservation() {
        ObjectNode csv = snapshot(), json = jsonSnapshot();
        assertDoesNotThrow(() -> EtlFileOutputContract.validateSnapshot(json));
        assertEquals(EtlArtifactFormat.JSON_ARRAY, EtlFileOutputContract.format(json));
        assertEquals(EtlArtifactFormat.CSV, EtlFileOutputContract.format(csv));
        assertEquals(csv.get("targetKeys"), json.get("targetKeys"));
        assertNotEquals(descriptor(csv).get("artifactId"), descriptor(json).get("artifactId"));
        assertEquals(0, json.path("connections").size());
    }

    @ParameterizedTest @ValueSource(strings = {"capability", "unknownCapability", "definition", "sink", "budget", "ndjson", "csvV2"})
    void rejectsJsonCapabilityAndFrozenFormatDrift(String change) {
        ObjectNode snapshot = jsonSnapshot();
        switch (change) {
            case "capability": snapshot.put("capabilityVersion", "file-output-v1"); break;
            case "unknownCapability": snapshot.put("capabilityVersion", "file-output-v3"); break;
            case "definition": ((ObjectNode) snapshot.at("/definition/nodes/2/config")).put("format", "CSV"); break;
            case "sink": ((ObjectNode) snapshot.at("/plan/sink")).put("format", "CSV"); break;
            case "budget": ((ObjectNode) snapshot.at("/plan/budgets")).put("format", "CSV"); break;
            case "ndjson":
                ((ObjectNode) snapshot.at("/definition/nodes/2/config")).put("format", "NDJSON");
                ((ObjectNode) snapshot.at("/plan/sink")).put("format", "NDJSON");
                ((ObjectNode) snapshot.at("/plan/budgets")).put("format", "NDJSON"); break;
            default: snapshot = snapshot().put("capabilityVersion", "file-output-v2");
        }
        final ObjectNode changed = snapshot;
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(changed));
    }

    @Test void jsonDescriptorRequiresFrozenFormatAndAtLeastItsTwoBrackets() {
        ObjectNode value = descriptor(jsonSnapshot()).put("sizeBytes", 2).put("rowCount", 0);
        assertEquals(6, EtlFileOutputContract.descriptor(value, EtlArtifactFormat.JSON_ARRAY).size());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value));
        assertThrows(EtlGraphContract.ContractException.class,
                () -> EtlFileOutputContract.descriptor(descriptor(snapshot()), EtlArtifactFormat.JSON_ARRAY));
        for (ObjectNode invalid : new ObjectNode[]{value.deepCopy().put("sizeBytes", 1),
                value.deepCopy().put("format", "NDJSON"), value.deepCopy().put("filename", "out.json"),
                value.deepCopy().put("contentType", "application/json"), value.deepCopy().put("sizeBytes", "2")}) {
            assertThrows(EtlGraphContract.ContractException.class,
                    () -> EtlFileOutputContract.descriptor(invalid, EtlArtifactFormat.JSON_ARRAY));
        }
        assertEquals(".json", EtlArtifactFormat.JSON_ARRAY.extension());
        assertEquals("application/json;charset=UTF-8", EtlArtifactFormat.JSON_ARRAY.contentType());
        assertEquals(".csv", EtlArtifactFormat.CSV.extension());
        assertEquals("text/csv;charset=UTF-8", EtlArtifactFormat.CSV.contentType());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlArtifactFormat.fromName("../out.json"));
    }

    @ParameterizedTest @ValueSource(strings = {"connection", "target", "sameRoot", "step", "output", "budget", "source", "extraSink", "extraRoot"})
    void frozenBindingsCannotBeChanged(String change) {
        ObjectNode snapshot = snapshot();
        switch (change) {
            case "connection": snapshot.withArray("connections").addObject().put("id", 1); break;
            case "target": snapshot.withArray("targetKeys").set(0, JSON.getNodeFactory().textNode(repeat('e'))); break;
            case "sameRoot": ((ObjectNode) snapshot.at("/plan/sink")).put("storageIdentity", repeat('c')); break;
            case "step": ((ObjectNode) snapshot.at("/plan/steps/0")).put("nodeId", "other"); break;
            case "output": ((ObjectNode) snapshot.at("/plan/outputFields/0")).put("name", "other"); break;
            case "budget": ((ObjectNode) snapshot.at("/plan/budgets")).put("maxRows", 11); break;
            case "source": ((ObjectNode) snapshot.at("/plan/source")).put("assetId", "80000000-0000-8000-8000-000000000002"); break;
            case "extraSink": ((ObjectNode) snapshot.at("/plan/sink")).put("path", "/arbitrary"); break;
            default: snapshot.put("output", "/arbitrary");
        }
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.validateSnapshot(snapshot));
    }

    @ParameterizedTest @ValueSource(strings = {"artifactId", "nodeId", "format", "sizeBytes", "sha256", "rowCount"})
    void descriptorRequiresAllSixFieldsAndStrictTypes(String name) {
        ObjectNode value = descriptor(snapshot());
        value.remove(name);
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value));
        value.set(name, JSON.nullNode());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value));
    }

    @Test void descriptorRejectsPathsInvalidHashesAndCoercedCounters() {
        ObjectNode value = descriptor(snapshot());
        assertEquals(6, EtlFileOutputContract.descriptor(value).size());
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("path", "/tmp/out.csv")));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("sha256", repeat('A'))));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("sizeBytes", "8")));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("rowCount", 1.0)));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("sizeBytes", 0)));
        assertThrows(EtlGraphContract.ContractException.class, () -> EtlFileOutputContract.descriptor(value.deepCopy().put("rowCount", 100001)));
    }

    @Test void metadataNumericWidthsSurviveDurableJsonRoundTrip() throws Exception {
        ObjectNode snapshot = snapshot();
        ObjectNode metadata = EtlFileOutputTestSupport.metadata(snapshot());
        ObjectNode loaded = (ObjectNode) new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readTree(metadata.toString());
        assertNotEquals(metadata, loaded);
        assertTrue(EtlChainPlanner.same(metadata, loaded));
        loaded.put("rowCount", 2);
        assertFalse(EtlChainPlanner.same(metadata, loaded));
    }

    @Test void capacityAccountsForPeakLinksAndRejectsOverflow() {
        long max = EtlArtifactStore.MAX_STORE_BYTES;
        assertDoesNotThrow(() -> EtlArtifactStore.checkCapacity(max - 8192, 254, 8192, 2));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(max - 8191, 254, 8192, 2));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(0, 255, 4096, 2));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(0, 254, 67108864, 3));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(Long.MAX_VALUE, 0, 1, 1));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(0, 0, Long.MAX_VALUE, 1));
        assertThrows(EtlFlowException.class, () -> EtlArtifactStore.checkCapacity(-1, 0, 1, 1));
    }
}
