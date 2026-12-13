package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Every semantic rejection uses the actual bytes' correct size and hash. */
class EtlRejectContentVerifierTest {
    @TempDir Path temporary;

    @Test void fieldsRemainFrozenAndNeitherGetterCanRebindTheOriginalPlan() throws Exception {
        ArrayNode fields = fields("STRING", true);
        EtlRejectArtifactContract.Plan plan = plan(fields, budget());
        String identity = plan.identity().toString(), binding = plan.storageBindingHash();
        ((ObjectNode) fields.get(0)).put("name", "caller");
        ((ObjectNode) plan.recordFields().get(0)).put("name", "getter");
        plan.budget().put("maxRows", 0);
        assertEquals("x", plan.recordFields().get(0).path("name").textValue());
        assertEquals(identity, plan.identity().toString()); assertEquals(binding, plan.storageBindingHash());
        valid(plan, envelope("\"雪😀\\n\\\"\""));
    }

    @Test void integersUseTheTokenAndExactSignedLongRangeWithoutCoercion() throws Exception {
        EtlRejectArtifactContract.Plan plan = plan(fields("INT64", false), budget());
        for (String value : Arrays.asList("0", "-1", "-9223372036854775808", "9223372036854775807")) valid(plan, envelope(value));
        for (String value : Arrays.asList("-0", "01", "+1", "1.0", "1e0", "9223372036854775808",
                "-9223372036854775809", "\"1\"", "null", "true", "{}", "[]")) invalid(plan, envelope(value));
    }

    @Test void decimalsPreserveScaleExtremeZeroAndDeclaredIntegerDigits() throws Exception {
        ArrayNode fields = fields("DECIMAL", false);
        ((ObjectNode) fields.get(0)).put("precision", 5).put("scale", 2);
        EtlRejectArtifactContract.Plan plan = plan(fields, budget());
        for (String value : Arrays.asList("1.20", "999.99", "-0.00", "0E+2147483648", "0.0E+2147483649")) valid(plan, envelope(value));
        for (String value : Arrays.asList("1.2300", "1000", "0E+2147483649", "0E-2147483648",
                "1E+2147483648", "1e999999999999999999999999", "\"1.20\"")) invalid(plan, envelope(value));
    }

    @Test void numericTokensStopAt4096WithoutExpandingAnExponent() throws Exception {
        ArrayNode fields = fields("DECIMAL", false);
        ((ObjectNode) fields.get(0)).put("precision", 1000).put("scale", 0);
        EtlRejectArtifactContract.Plan plan = plan(fields, budget());
        String exact = "0." + repeat('0', 4089) + "e4089";
        assertEquals(4096, exact.length()); valid(plan, envelope(exact));
        String over = "0." + repeat('0', 4090) + "e4090";
        assertEquals(4097, over.length()); invalid(plan, envelope(over));
        valid(plan, envelope("1" + repeat('0', 999)));
        invalid(plan, envelope("1" + repeat('0', 1000)));
    }

    @Test void metadataMembersAndDecodedNamesMustMatchExactlyOnceIncludingIndexZero() throws Exception {
        EtlRejectArtifactContract.Plan plan = plan(fields("INT64", true), budget());
        String good = envelope("0");
        valid(plan, good);
        for (String body : Arrays.asList(good.replace("\"guard\"", "\"other\""), good.replace("\"ruleIndex\":0", "\"ruleIndex\":1"),
                good.replace("\"fieldIndex\":0", "\"fieldIndex\":null"), good.replace("\"fieldIndex\":0,", ""),
                good.replace("\"schemaVersion\":1", "\"schemaVersion\":1.0"),
                good.replace("\"record\":", "\"extra\":0,\"record\":"),
                good.replace("\"x\":0", "\"x\":0,\"\\u0078\":0"), good.replace("\"x\":0", "\"X\":0"),
                good.replace("\"x\":0", ""), good.replace("\"nodeId\":", "\"nodeId\":\"guard\",\"nodeId\":"))) invalid(plan, body);
        EtlRejectArtifactContract.Plan nullableIndex = EtlRejectArtifactContract.plan(EtlRejectArtifactContractTest.RUN, 1,
                EtlRejectArtifactContractTest.SNAPSHOT, EtlRejectArtifactContractTest.PRIMARY, EtlRejectArtifactContractTest.STORAGE,
                "guard", 0, null, fields("INT64", true), budget());
        valid(nullableIndex, good.replace("\"fieldIndex\":0", "\"fieldIndex\":null"));
        invalid(nullableIndex, good);
    }

    @Test void publishedLinesRejectBlankCrLfBomTrailingRootsAndIncompleteEof() throws Exception {
        EtlRejectArtifactContract.Plan plan = plan(fields("INT64", true), budget());
        String good = envelope("0");
        for (String body : Arrays.asList("{}\n", "[]\n", "true\n", "\n", " \t\n", good + "\n", good.replace("\n", "\r\n"),
                good.substring(0, good.length() - 1), good.replace("\n", "{}\n"), "\ufeff" + good,
                good.replace("\"x\":0", "\"x\":{\"nested\":0}"), good.replace("\"x\":0", "\"x\":[0]"))) invalid(plan, body);
        valid(plan, good.replace("\"record\":", " \"record\" : ").replace("}\n", "} \t\n"));
        invalid(plan, good + envelope("\"second-invalid\""));
    }

    @Test void stringCodePointsAndDecodedUtf8HaveIndependentExactLimits() throws Exception {
        ArrayNode fields = fields("STRING", true); ((ObjectNode) fields.get(0)).put("maxLength", 1);
        valid(plan(fields, budget().put("maxFieldBytes", 4)), envelope("\"😀\""));
        valid(plan(fields, budget().put("maxFieldBytes", 3)), envelope("\"\\u96ea\""));
        invalid(plan(fields, budget().put("maxFieldBytes", 3)), envelope("\"😀\""));
        invalid(plan(fields, budget()), envelope("\"ab\""));
        for (String value : Arrays.asList("\"\\uD800\"", "\"\\uDC00\"", "\"\\uFEFF\"", "\"\ufeff\"")) invalid(plan(fields, budget()), envelope(value));
        byte[] malformed = envelope("\"A\"").getBytes(StandardCharsets.UTF_8);
        for (byte[] sequence : Arrays.asList(new byte[]{(byte)0xc0,(byte)0xaf}, new byte[]{(byte)0xed,(byte)0xa0,(byte)0x80},
                new byte[]{(byte)0xf4,(byte)0x90,(byte)0x80,(byte)0x80})) {
            int at = new String(malformed, StandardCharsets.UTF_8).indexOf("A");
            byte[] changed = new byte[malformed.length - 1 + sequence.length];
            System.arraycopy(malformed, 0, changed, 0, at); System.arraycopy(sequence, 0, changed, at, sequence.length);
            System.arraycopy(malformed, at + 1, changed, at + sequence.length, malformed.length - at - 1);
            invalid(plan(fields, budget()), changed, 1);
        }
    }

    @Test void booleansNullAndEmptyValuesRetainTheirOwnBudgets() throws Exception {
        valid(plan(fields("BOOLEAN", true), budget().put("maxFieldBytes", 4)), envelope("true"));
        valid(plan(fields("BOOLEAN", true), budget().put("maxFieldBytes", 5)), envelope("false"));
        invalid(plan(fields("BOOLEAN", true), budget().put("maxFieldBytes", 4)), envelope("false"));
        valid(plan(fields("BOOLEAN", true), budget().put("maxFieldBytes", 4)), envelope("null"));
        invalid(plan(fields("BOOLEAN", true), budget().put("maxFieldBytes", 3)), envelope("null"));
        invalid(plan(fields("BOOLEAN", false), budget()), envelope("null"));
        invalid(plan(fields("BOOLEAN", false), budget()), envelope("0"));
        valid(plan(fields("STRING", true), budget().put("maxFieldBytes", 1)), envelope("\"\""));
        valid(plan(fields("BINARY", true), budget().put("maxFieldBytes", 1)), envelope("\"\""));
    }

    @Test void binaryRequiresCanonicalPaddingDecodedLengthAndEncodedFieldBudget() throws Exception {
        ArrayNode fields = fields("BINARY", false); ((ObjectNode) fields.get(0)).put("maxLength", 1);
        valid(plan(fields, budget().put("maxFieldBytes", 4)), envelope("\"AA==\""));
        invalid(plan(fields, budget().put("maxFieldBytes", 3)), envelope("\"AA==\""));
        for (String value : Arrays.asList("AA", "AB==", "__==", " AA==", "AAA=", "null"))
            invalid(plan(fields, budget()), envelope("\"" + value + "\""));
    }

    @Test void temporalTypesRejectNormalizationAndCheckNanosAndFormattedBytes() throws Exception {
        valid(plan(fields("DATE", false), budget()), envelope("\"2024-02-29\""));
        invalid(plan(fields("DATE", false), budget()), envelope("\"2023-02-29\""));
        for (String type : Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT")) {
            ArrayNode fields = fields(type, false); ((ObjectNode) fields.get(0)).put("fractionalSecondPrecision", 3);
            String prefix = type.equals("TIME") ? "" : "2024-02-29T", suffix = type.equals("INSTANT") ? "Z" : "";
            valid(plan(fields, budget()), envelope("\"" + prefix + "12:34:56.123" + suffix + "\""));
            invalid(plan(fields, budget()), envelope("\"" + prefix + "12:34:56.1234" + suffix + "\""));
            invalid(plan(fields, budget()), envelope("\"" + prefix + "24:00:00" + suffix + "\""));
        }
        invalid(plan(fields("INSTANT", false), budget()), envelope("\"2016-12-31T23:59:60Z\""));
        invalid(plan(fields("LOCAL_DATETIME", false), budget()), envelope("\"2024-02-29T12:34:56Z\""));
        // Parsing is legal; the official formatter adds seconds and must also fit.
        invalid(plan(fields("TIME", false), budget().put("maxFieldBytes", 5)), envelope("\"12:34\""));
    }

    @Test void allFourBudgetsAndActualRowCountIncludeEveryLf() throws Exception {
        ArrayNode fields = fields("INT64", true);
        String good = envelope("0"); int bytes = good.getBytes(StandardCharsets.UTF_8).length;
        valid(plan(fields, budget().put("maxRows", 1).put("maxBytes", bytes).put("maxFieldBytes", 1).put("maxEnvelopeBytes", bytes)), good);
        invalid(plan(fields, budget().put("maxEnvelopeBytes", bytes - 1).put("maxFieldBytes", 1)), good);
        invalid(plan(fields, budget().put("maxRows", 1)), good + good);
        invalid(plan(fields, budget()), good.getBytes(StandardCharsets.UTF_8), 2);
        valid(plan(fields, budget().put("maxRows", 2)), good + good);
        ArrayNode longName = fields("STRING", true); ((ObjectNode) longName.get(0)).put("name", "longerThanTheUnusedFieldBudget");
        valid(plan(longName, budget().put("maxRows", 0).put("maxBytes", 1).put("maxEnvelopeBytes", 1).put("maxFieldBytes", 1)), "");
    }

    @Test void maximumEnvelopeSpansManyReadBlocksAndBoundsEachFieldBeforeParsing() throws Exception {
        final int fieldLimit = 1048576, envelopeLimit = 8388608;
        ArrayNode fields = JsonNodeFactory.instance.arrayNode();
        StringBuilder empty = new StringBuilder("{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{");
        for (int index = 0; index < 8; index++) {
            fields.addObject().put("name", "s" + index).put("type", "STRING").put("nullable", false).put("maxLength", fieldLimit);
            if (index > 0) empty.append(',');
            empty.append('"').append('s').append(index).append("\":\"\"");
        }
        empty.append("}}\n");
        int payload = envelopeLimit - empty.length();
        String body = empty.toString();
        for (int index = 0; index < 8; index++) {
            int count = Math.min(fieldLimit, payload); payload -= count;
            body = body.replace("\"s" + index + "\":\"\"", "\"s" + index + "\":\"" + repeat('a', count) + "\"");
        }
        assertEquals(0, payload); assertEquals(envelopeLimit, body.length());
        EtlRejectArtifactContract.Plan plan = plan(fields, budget().put("maxRows", 1).put("maxBytes", envelopeLimit * 2L)
                .put("maxFieldBytes", fieldLimit).put("maxEnvelopeBytes", envelopeLimit));
        valid(plan, body);
        invalid(plan, body.substring(0, body.length() - 1) + " \n");
        String tooWide = body.replace("\"s0\":\"", "\"s0\":\"a").replace("\"s7\":\"a", "\"s7\":\"");
        assertEquals(body.length(), tooWide.length());
        invalid(plan, tooWide);
    }

    private void valid(EtlRejectArtifactContract.Plan plan, String body) throws Exception {
        byte[] raw = body.getBytes(StandardCharsets.UTF_8); verify(plan, raw, body.isEmpty() ? 0 : body.split("\n", -1).length - 1);
    }
    private void invalid(EtlRejectArtifactContract.Plan plan, String body) throws Exception {
        invalid(plan, body.getBytes(StandardCharsets.UTF_8), 1);
    }
    private void invalid(EtlRejectArtifactContract.Plan plan, byte[] raw, long rows) throws Exception {
        EtlFlowException failure = assertThrows(EtlFlowException.class, () -> verify(plan, raw, rows));
        assertEquals("ETL_REJECT_CONTENT_INVALID", failure.getCode()); assertNull(failure.getCause());
    }
    private void verify(EtlRejectArtifactContract.Plan plan, byte[] raw, long rows) throws Exception {
        ObjectNode descriptor = plan.identity().put("rowCount", rows).put("sizeBytes", raw.length).put("sha256", hash(raw));
        Path file = temporary.resolve(UUID.randomUUID() + ".ndjson"); Files.write(file, raw, StandardOpenOption.CREATE_NEW);
        try (FileChannel input = FileChannel.open(file, StandardOpenOption.READ)) { EtlRejectContentVerifier.verify(input, plan, descriptor); }
    }
    static String envelope(String value) { return "{\"schemaVersion\":1,\"nodeId\":\"guard\",\"ruleIndex\":0,\"fieldIndex\":0,\"record\":{\"x\":" + value + "}}\n"; }
    static ArrayNode fields(String type, boolean nullable) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode(); ObjectNode field = result.addObject().put("name", "x").put("type", type).put("nullable", nullable);
        if (type.equals("STRING") || type.equals("BINARY")) field.put("maxLength", 128);
        if (type.equals("DECIMAL")) field.put("precision", 38).put("scale", 6);
        if (Arrays.asList("TIME", "LOCAL_DATETIME", "INSTANT").contains(type)) field.put("fractionalSecondPrecision", 9);
        return result;
    }
    static ObjectNode budget() { return EtlRejectArtifactContractTest.budget(); }
    static EtlRejectArtifactContract.Plan plan(ArrayNode fields, ObjectNode budget) { return EtlRejectArtifactContractTest.plan(1, 0, fields, budget); }
    static String repeat(char value, int count) { char[] raw = new char[count]; Arrays.fill(raw, value); return new String(raw); }
    static String hash(byte[] raw) throws Exception {
        StringBuilder result = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(raw)) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
