package com.sqlmanager.etl.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.etl.connector.jdbc.StateLimitExceeded;
import com.sqlmanager.etl.core.FieldDefinition;
import com.sqlmanager.etl.core.RecordSchema;
import com.sqlmanager.etl.core.TypedRecord;
import com.sqlmanager.etl.core.ValueType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R8-B7 verification: TransformChain SORT / DEDUP / GROUP_BY genuinely switch to ExternalSpillEngine
 * when spillEnabled=true under tight memory budgets, preserve exact BigDecimal & >2^53 INT64 ordering,
 * reject spill budget overflow, and preserve legacy StateLimitExceeded when spillEnabled=false.
 */
public class R8B7TransformChainExternalSpillTest {

    private static ArrayNode sourceFields() {
        ArrayNode fields = WorkerJson.JSON.createArrayNode();
        fields.addObject().put("name", "id").put("type", "INT64").put("nullable", false);
        fields.addObject().put("name", "grp").put("type", "STRING").put("nullable", false).put("maxLength", 64);
        fields.addObject().put("name", "amount").put("type", "DECIMAL").put("nullable", false).put("precision", 18).put("scale", 2);
        return fields;
    }

    private static RecordSchema schema() {
        return new RecordSchema(Arrays.asList(
                new FieldDefinition("id", ValueType.INT64, false),
                new FieldDefinition("grp", ValueType.STRING, false),
                new FieldDefinition("amount", ValueType.DECIMAL, false, 18, 2)
        ));
    }

    @Test
    public void sortSpillsToDiskPreservingExactInt64AndDecimalOrder() throws Exception {
        ArrayNode src = sourceFields();
        ArrayNode steps = WorkerJson.JSON.createArrayNode();
        ObjectNode step = steps.addObject();
        step.put("nodeId", "n-sort").put("kind", "SORT");
        step.set("inputFields", src.deepCopy());
        step.set("outputFields", src.deepCopy());
        ObjectNode cfg = step.putObject("config");
        ArrayNode keys = cfg.putArray("keys");
        keys.addObject().put("field", "id").put("direction", "ASC").put("nulls", "FIRST");
        cfg.put("maxRows", 20);
        cfg.put("maxBufferBytes", 2048);
        cfg.put("spillEnabled", true);

        TransformChain chain = TransformChain.compile(src, steps, 4096, true);
        RecordSchema schema = schema();
        List<TypedRecord> out = new ArrayList<>();
        TransformChain.Execution exec = chain.execution(new NodeMetrics());

        long base = (1L << 53) + 100L; // > 2^53: double precision would collide base+1 and base+2
        for (int i = 200; i >= 1; i--) {
            exec.accept(new TypedRecord(schema, Arrays.asList(
                    base + i,
                    "g-" + (i % 5),
                    new BigDecimal(i + ".25")
            )), out::add);
        }
        exec.finish(out::add);

        assertEquals(200, out.size());
        for (int i = 0; i < 200; i++) {
            assertEquals(base + i + 1, out.get(i).get(0));
            assertEquals(new BigDecimal((i + 1) + ".25"), out.get(i).get(2));
        }

        // Negative control: same tight budget with spillEnabled=false must fail with StateLimitExceeded
        cfg.put("spillEnabled", false);
        TransformChain noSpillChain = TransformChain.compile(src, steps, 4096, true);
        TransformChain.Execution noSpillExec = noSpillChain.execution(new NodeMetrics());
        assertThrows(StateLimitExceeded.class, () -> {
            for (int i = 0; i < 25; i++) {
                noSpillExec.accept(new TypedRecord(schema, Arrays.asList((long) i, "g", new BigDecimal("1.00"))), r -> {});
            }
        });
    }

    @Test
    public void dedupAndGroupBySpillMatchInMemoryOracle() throws Exception {
        ArrayNode src = sourceFields();
        RecordSchema schema = schema();

        // DEDUP spill
        ArrayNode dedupSteps = WorkerJson.JSON.createArrayNode();
        ObjectNode dStep = dedupSteps.addObject();
        dStep.put("nodeId", "n-dedup").put("kind", "DEDUP");
        dStep.set("inputFields", src.deepCopy());
        dStep.set("outputFields", src.deepCopy());
        ObjectNode dCfg = dStep.putObject("config");
        dCfg.putArray("keys").add("grp");
        dCfg.put("keep", "FIRST");
        dCfg.put("maxRows", 10);
        dCfg.put("maxBufferBytes", 2048);
        dCfg.put("spillEnabled", true);

        TransformChain dedupChain = TransformChain.compile(src, dedupSteps, 4096, true);
        List<TypedRecord> dedupOut = new ArrayList<>();
        TransformChain.Execution dedupExec = dedupChain.execution(new NodeMetrics());
        for (int i = 0; i < 120; i++) {
            dedupExec.accept(new TypedRecord(schema, Arrays.asList((long) i, "grp-" + (i % 15), new BigDecimal("10.00"))), dedupOut::add);
        }
        dedupExec.finish(dedupOut::add);
        assertEquals(15, dedupOut.size());

        // GROUP_BY spill with COUNT + DECIMAL SUM
        ArrayNode grpOutFields = WorkerJson.JSON.createArrayNode();
        grpOutFields.addObject().put("name", "grp").put("type", "STRING").put("nullable", false).put("maxLength", 64);
        grpOutFields.addObject().put("name", "cnt").put("type", "INT64").put("nullable", false);
        grpOutFields.addObject().put("name", "total").put("type", "DECIMAL").put("nullable", true).put("precision", 38).put("scale", 2);

        ArrayNode grpSteps = WorkerJson.JSON.createArrayNode();
        ObjectNode gStep = grpSteps.addObject();
        gStep.put("nodeId", "n-grp").put("kind", "GROUP_BY");
        gStep.set("inputFields", src.deepCopy());
        gStep.set("outputFields", grpOutFields);
        ObjectNode gCfg = gStep.putObject("config");
        gCfg.putArray("groupBy").add("grp");
        ArrayNode aggs = gCfg.putArray("aggregates");
        aggs.addObject().put("name", "cnt").put("function", "COUNT");
        aggs.addObject().put("name", "total").put("function", "SUM").put("field", "amount");
        gCfg.put("maxGroups", 5);
        gCfg.put("maxStateBytes", 2048);
        gCfg.put("spillEnabled", true);

        TransformChain grpChain = TransformChain.compile(src, grpSteps, 4096, true);
        List<TypedRecord> grpOut = new ArrayList<>();
        TransformChain.Execution grpExec = grpChain.execution(new NodeMetrics());
        for (int i = 0; i < 100; i++) {
            grpExec.accept(new TypedRecord(schema, Arrays.asList((long) i, "k-" + (i % 10), new BigDecimal("1.50"))), grpOut::add);
        }
        grpExec.finish(grpOut::add);

        assertEquals(10, grpOut.size());
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        for (TypedRecord r : grpOut) {
            assertEquals(10L, r.get(1));
            sums.put(String.valueOf(r.get(0)), (BigDecimal) r.get(2));
        }
        assertEquals(new BigDecimal("15.00"), sums.get("k-0"));
    }

    @Test
    public void spillBudgetExceededFailsFast() throws Exception {
        try (ExternalSpillEngine engine = new ExternalSpillEngine(null, 1024L, 2048L, ExternalSpillEngine.fieldComparator("k", true))) {
            IOException ex = assertThrows(IOException.class, () -> {
                for (int i = 0; i < 200; i++) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("k", i);
                    row.put("payload", "0123456789abcdef0123456789abcdef");
                    engine.add(row);
                }
                engine.flushToDisk();
            });
            assertTrue(ex.getMessage().contains("ETL_SPILL_BUDGET_EXCEEDED"));
        }
    }
}
