package com.sqlmanager.common.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cipher properties that make version/scope substitution an authentication failure. */
class SecretCipherTest {

    private static String key(int seed) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (seed + i);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static SecretCipher cipher() {
        Map<String, String> keyring = new LinkedHashMap<>();
        keyring.put("k1", key(1));
        keyring.put("k2", key(2));
        return new SecretCipher(keyring, "k1");
    }

    @Test
    void roundTripBindsExactIdentity() {
        SecretCipher cipher = cipher();
        String cipherText = cipher.encrypt("PROJECT", 12L, "11111111-2222-3333-4444-555555555555", 3L, "s3cret");
        assertTrue(cipherText.startsWith("v2:k1:"));
        assertEquals("s3cret", cipher.decrypt(cipherText, "PROJECT", 12L,
                "11111111-2222-3333-4444-555555555555", 3L));
    }

    @Test
    void wrongScopeSecretOrVersionFailsAuthentication() {
        SecretCipher cipher = cipher();
        String id = "11111111-2222-3333-4444-555555555555";
        String cipherText = cipher.encrypt("PROJECT", 12L, id, 3L, "s3cret");
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(cipherText, "PROJECT", 13L, id, 3L));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(cipherText, "GLOBAL", 0L, id, 3L));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(cipherText, "PROJECT", 12L,
                "99999999-2222-3333-4444-555555555555", 3L));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(cipherText, "PROJECT", 12L, id, 4L));
    }

    @Test
    void digestIsDeterministicAndVersionBound() {
        SecretCipher cipher = cipher();
        String id = "11111111-2222-3333-4444-555555555555";
        String first = cipher.encrypt("GLOBAL", 0L, id, 1L, "value");
        String second = cipher.encrypt("GLOBAL", 0L, id, 2L, "value");
        assertNotEquals(first, second);
        assertEquals(cipher.digest("GLOBAL", 0L, id, 1L, first),
                cipher.digest("GLOBAL", 0L, id, 1L, first));
        assertNotEquals(cipher.digest("GLOBAL", 0L, id, 1L, first),
                cipher.digest("GLOBAL", 0L, id, 2L, second));
    }

    @Test
    void missingActiveKeyIsReadOnlyAndRefusesEncryption() {
        Map<String, String> keyring = new LinkedHashMap<>();
        keyring.put("k1", key(1));
        SecretCipher readOnly = new SecretCipher(keyring, "");
        assertFalse(readOnly.canEncrypt());
        assertThrows(IllegalStateException.class,
                () -> readOnly.encrypt("GLOBAL", 0L, "11111111-2222-3333-4444-555555555555", 1L, "v"));
    }

    @Test
    void unknownActiveKeyFailsAtConstruction() {
        Map<String, String> keyring = new LinkedHashMap<>();
        keyring.put("k1", key(1));
        assertThrows(IllegalStateException.class, () -> new SecretCipher(keyring, "missing"));
    }

    @Test
    void aadUsesTheDocumentedByteForm() {
        assertEquals("v2\nS\nPROJECT\n12\n11111111-2222-3333-4444-555555555555\n3",
                new String(SecretCipher.aad("PROJECT", 12L, "11111111-2222-3333-4444-555555555555", 3L),
                        StandardCharsets.UTF_8));
    }
}
