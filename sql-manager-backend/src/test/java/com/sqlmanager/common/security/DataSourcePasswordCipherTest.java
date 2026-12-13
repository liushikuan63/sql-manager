package com.sqlmanager.common.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataSourcePasswordCipherTest {

    @Test
    void encryptsWithFreshIvAndRoundTrips() {
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(keyFor((byte) 1));

        String first = cipher.encrypt("p@ssword|with\\characters");
        String second = cipher.encrypt("p@ssword|with\\characters");

        assertTrue(first.startsWith("v1:"));
        assertNotEquals(first, second, "AES-GCM must use a fresh IV for each value");
        assertEquals("p@ssword|with\\characters", cipher.decrypt(first));
        assertEquals("p@ssword|with\\characters", cipher.decrypt(second));
    }

    @Test
    void decryptsIndependentSchema8DatasourceGoldenVectorAndRejectsWrongVersionBinding() {
        java.util.Map<String, String> keys = java.util.Collections.singletonMap(
                "test-key", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(
                keyFor((byte) 9), keys, true, true);
        String vector = "v2:test-key:oKGio6SlpqeoqaqrgXcQSSClL88DFvSkaAikF28UfLSbqD2AXbzQXocNXg";

        assertEquals("golden-password", cipher.decryptVersion(vector, 42L, 3L));
        assertThrows(IllegalStateException.class, () -> cipher.decryptVersion(vector, 42L, 4L));
        assertThrows(IllegalStateException.class, () -> cipher.decryptVersion(vector, 43L, 3L));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("v2:unknown:AAAA"),
                "generic decrypt must never treat a versioned ciphertext as plaintext");
    }

    @Test
    void unknownKeyMalformedV2AndCompatibilityDisabledFailClosed() {
        java.util.Map<String, String> keys = java.util.Collections.singletonMap(
                "test-key", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(keyFor((byte) 9), keys, true, true);
        assertThrows(IllegalStateException.class,
                () -> cipher.decryptVersion("v2:unknown:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=", 42L, 3L));
        assertThrows(IllegalStateException.class,
                () -> cipher.decryptVersion("v2:test-key:not-valid%%%", 42L, 3L));
        DataSourcePasswordCipher disabled = new DataSourcePasswordCipher(keyFor((byte) 9));
        assertThrows(IllegalStateException.class,
                () -> disabled.decryptVersion("v2:test-key:AAAA", 42L, 3L));
    }

    @Test
    void preservesLegacyPlaintextUntilItIsResaved() {
        DataSourcePasswordCipher cipher = new DataSourcePasswordCipher(keyFor((byte) 2));

        assertEquals("legacy-plaintext", cipher.decrypt("legacy-plaintext"));
        assertEquals("", cipher.encrypt(""));
    }

    @Test
    void rejectsWrongKeysAndMalformedConfiguration() {
        DataSourcePasswordCipher first = new DataSourcePasswordCipher(keyFor((byte) 3));
        DataSourcePasswordCipher second = new DataSourcePasswordCipher(keyFor((byte) 4));

        assertThrows(IllegalStateException.class, () -> second.decrypt(first.encrypt("secret")));
        assertThrows(IllegalStateException.class, () -> new DataSourcePasswordCipher("not-base64"));
    }

    private static String keyFor(byte seed) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (seed + i);
        }
        return Base64.getEncoder().encodeToString(bytes);
    }
}
