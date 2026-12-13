package com.sqlmanager.service.etl;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class EtlRejectRoleFrameBudgetTest {
    @Test void independentRawArtifactAndEnvelopeLimitsAreInclusive() throws Exception {
        accept(frame(object(4096)));
        reject(frame(object(4097)));
        String base = frame("{}");
        int envelope = bytes(base).length - 2;
        accept(spaces(1024 - envelope) + base);
        reject(spaces(1025 - envelope) + base);
        accept(spaces(1023 - envelope) + base + "\r");
        reject(spaces(1024 - envelope) + base + "\r");
        reject(base.replace(":{}", ":" + spaces(1024) + "{}"));
    }

    @Test void unicodeAndEscapedKeysUseOriginalByteOffsetsAndLexicalPayloadSize() throws Exception {
        String value = "{\"text\":\"中😀\"}";
        String exact = value.substring(0, value.length() - 1) + spaces(4096 - bytes(value).length) + "}";
        accept(frame(exact));
        reject(frame(exact.substring(0, exact.length() - 1) + " }"));
        accept("{\"\\u0061rtifact\":" + exact + "}");
        reject(frame("{\"text\":\"" + repeat("\\u4e2d", 700) + "\"}"));
        reject("{\"artifact\":null}");
        reject("{\"artifact\":[]}");
        reject("{\"nested\":{\"artifact\":{}}}");
    }

    @Test void strictInputAndResultBudgetStayIndependent() throws Exception {
        reject("{\"artifact\":{},\"\\u0061rtifact\":{}}");
        reject(frame("{}") + " {}");
        reject(frame("{\"deep\":" + repeat("[", 33) + "0" + repeat("]", 33) + "}"));
        byte[] malformed = bytes(frame("{\"text\":\"xx\"}"));
        for (int i = 0; i < malformed.length - 1; i++) if (malformed[i] == 'x' && malformed[i + 1] == 'x') {
            malformed[i] = (byte) 0xc0; malformed[i + 1] = (byte) 0xaf; break;
        }
        assertThrows(IOException.class, () -> EtlRejectRoleFrameBudget.validate(malformed));
        reject(spaces(16384) + frame("{}"));
        assertThrows(IOException.class, () -> EtlResultFrameBudget.validate(bytes(frame("{}"))));
        EtlResultFrameBudget.validate(bytes("{\"diagnostics\":{},\"rejectArtifact\":{}}"));
        reject("{\"diagnostics\":{},\"rejectArtifact\":{}}");
    }

    private static String frame(String artifact) { return "{\"artifact\":" + artifact + "}"; }
    private static String object(int size) { return "{" + spaces(size - 2) + "}"; }
    private static String spaces(int count) { return repeat(" ", count); }
    private static String repeat(String value, int count) { StringBuilder out = new StringBuilder(); for (int i = 0; i < count; i++) out.append(value); return out.toString(); }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static void accept(String text) throws Exception { EtlRejectRoleFrameBudget.validate(bytes(text)); }
    private static void reject(String text) { assertThrows(IOException.class, () -> accept(text)); }
}
