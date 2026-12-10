package com.sqlmanager.service.etl;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class EtlResultFrameBudgetTest {
    @Test void eachRawPayloadHasAnIndependentInclusive4096ByteLimit() throws Exception {
        accept(frame(object(4096), object(4096)));
        reject(frame(object(4097), "{}")); reject(frame("{}", object(4097)));
    }

    @Test void envelopeIncludesKeysPunctuationRootWhitespaceAndCarriageReturn() throws Exception {
        String base = frame("{}", "{}"); int envelope = bytes(base).length - 4;
        accept(spaces(1024 - envelope) + base);
        reject(spaces(1025 - envelope) + base);
        accept(spaces(1023 - envelope) + base + "\r");
        reject(spaces(1024 - envelope) + base + "\r");
        reject(base.replace(":{}", ":" + spaces(1024) + "{}"));
    }

    @Test void payloadWhitespaceAndEscapesAreChargedBeforeNormalization() throws Exception {
        String large = object(4097);
        assertEquals(new com.fasterxml.jackson.databind.ObjectMapper().readTree(bytes(frame("{}", "{}"))), new com.fasterxml.jackson.databind.ObjectMapper().readTree(bytes(frame(large, "{}"))));
        reject(frame(large, "{}"));
        String escaped = "{\"text\":\"" + repeat("\\u4e2d", 700) + "\"}";
        assertTrue(bytes(escaped).length > 4096); reject(frame(escaped, "{}"));
    }

    @Test void unicodeOffsetsAreByteOffsetsAndBothPayloadOrdersWork() throws Exception {
        String value = "{\"text\":\"中😀\"}";
        int padding = 4096 - bytes(value).length;
        String exact = value.substring(0, value.length() - 1) + spaces(padding) + "}";
        accept(frame(exact, "{}")); reject(frame(exact.substring(0, exact.length() - 1) + " }", "{}"));
        accept("{\"rejectArtifact\":{},\"diagnostics\":" + exact + "}");
        accept("{\"\\u0064iagnostics\":" + exact + ",\"rejectArtifact\":{}}");
    }

    @Test void nestedNamesDoNotIdentifyTopLevelPayloads() throws Exception {
        accept(frame("{\"rejectArtifact\":{\"diagnostics\":\"中😀\"}}", "{}"));
        reject("{\"nested\":{\"diagnostics\":{},\"rejectArtifact\":{}}}");
        reject("{\"diagnostics\":null,\"rejectArtifact\":{}}");
        reject("{\"diagnostics\":{},\"rejectArtifact\":[]}");
    }

    @Test void strictUnicodeDuplicateKeysDepthAndSingleRootChecksRemain() throws Exception {
        reject("{\"diagnostics\":{},\"\\u0064iagnostics\":{},\"rejectArtifact\":{}}");
        reject(frame("{}", "{}") + " {}");
        reject(frame("{\"deep\":" + repeat("[", 33) + "0" + repeat("]", 33) + "}", "{}"));
        byte[] invalid = bytes(frame("{\"text\":\"xx\"}", "{}"));
        for (int i = 0; i < invalid.length - 1; i++) if (invalid[i] == 'x' && invalid[i + 1] == 'x') {
            invalid[i] = (byte) 0xc0; invalid[i + 1] = (byte) 0xaf; break;
        }
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(invalid));
    }

    @Test void frameLimitRemains16384EvenWhenIndividualBudgetsAlsoReject() throws Exception {
        String base = frame("{}", "{}");
        reject(spaces(16384 - bytes(base).length) + base);
        reject(spaces(16385 - bytes(base).length) + base);
    }

    /** EXP-11D: the paid payload set is diagnostics, rejectArtifact and the sink section. */
    @Test void theSinkSectionIsPaidAndTheExpectedCountIsCallerDecided() throws Exception {
        String three = "{\"diagnostics\":{},\"rejectArtifact\":{},\"sinks\":[{\"nodeId\":\"a\"},{\"nodeId\":\"b\"}]}";
        EtlResultFrameBudget.validate(bytes(three), 3);
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes(three), 2));
        String onlySinks = "{\"sinks\":[{\"nodeId\":\"a\"},{\"nodeId\":\"b\"}]}";
        EtlResultFrameBudget.validate(bytes(onlySinks), 1);
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes(onlySinks), 2));
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes(onlySinks), 0));
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes(onlySinks), 4));
        // A single-payload frame that also carries a sink section no longer matches the expectation.
        EtlResultFrameBudget.validate(bytes("{\"diagnostics\":{},\"sinks\":[{\"nodeId\":\"a\"},{\"nodeId\":\"b\"}]}"), 2);
    }

    @Test void theSinkSectionMustBeAnArrayAndIsChargedAgainstTheSame4096ByteBudget() throws Exception {
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes("{\"sinks\":{}}"), 1));
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes("{\"sinks\":null}"), 1));
        EtlResultFrameBudget.validate(bytes("{\"sinks\":[" + spaces(4094) + "]}"), 1);
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes("{\"sinks\":[" + spaces(4095) + "]}"), 1));
    }

    private static String frame(String diagnostics, String reject) {
        return "{\"diagnostics\":" + diagnostics + ",\"rejectArtifact\":" + reject + "}";
    }
    private static String object(int size) { return "{" + spaces(size - 2) + "}"; }
    private static String spaces(int count) { return repeat(" ", count); }
    private static String repeat(String text, int count) { StringBuilder out = new StringBuilder(); for (int i = 0; i < count; i++) out.append(text); return out.toString(); }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static void accept(String text) throws Exception { EtlResultFrameBudget.validate(bytes(text), 2); }
    private static void reject(String text) { assertThrows(IOException.class, () -> accept(text)); }
}
