package com.sqlmanager.common.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AES-256-GCM cipher for ETL secret values (EXP-15B v8).
 *
 * <p>Envelope: {@code v2:<keyId>:<base64url(nonce + ciphertext + tag)>}. The additional
 * authenticated data binds a ciphertext to its exact scope, secret identity and version:
 * {@code v2\nS\n<scopeType>\n<scopeId>\n<secretId>\n<versionNo>}. A ciphertext copied to another
 * scope, secret or version therefore fails authentication instead of decrypting.
 *
 * <p>The keyring is a JSON object keyed by key id; every key must decode to exactly 32 bytes and
 * ids must match {@code [A-Za-z0-9_-]{1,32}}. When no active key id is configured the cipher is
 * readable-only and every encrypt attempt fails closed; it never guesses a key.
 */
@Component
public class SecretCipher {

    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String KEY_ID_PATTERN = "[A-Za-z0-9_-]{1,32}";

    private final Map<String, SecretKeySpec> keyring;
    private final String activeKeyId;
    private final SecureRandom secureRandom = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    public SecretCipher(
            @Value("${app.security.data-source-encryption-key:}") String legacyKey,
            @Value("${app.security.secret-encryption-keys-json:{}}") String configuredKeysJson,
            @Value("${app.security.active-secret-key-id:}") String activeKeyId) {
        this(buildKeyring(legacyKey, configuredKeysJson), activeKeyId);
    }

    /** Fixture/test constructor with an explicit keyring map. */
    public SecretCipher(Map<String, String> rawKeyring, String activeKeyId) {
        Map<String, SecretKeySpec> parsed = new LinkedHashMap<>();
        if (rawKeyring != null) {
            for (Map.Entry<String, String> entry : rawKeyring.entrySet()) {
                String id = entry.getKey();
                if (id == null || !id.matches(KEY_ID_PATTERN)) {
                    throw new IllegalStateException("secret key ring contains an invalid key id");
                }
                parsed.put(id, new SecretKeySpec(decodeKey(entry.getValue()), "AES"));
            }
        }
        this.keyring = Collections.unmodifiableMap(parsed);
        if (activeKeyId != null && !activeKeyId.trim().isEmpty()) {
            if (!activeKeyId.matches(KEY_ID_PATTERN) || !this.keyring.containsKey(activeKeyId)) {
                throw new IllegalStateException("active secret key id is invalid or absent from the key ring");
            }
            this.activeKeyId = activeKeyId;
        } else {
            this.activeKeyId = null;
        }
    }

    private static Map<String, String> buildKeyring(String legacyKey, String json) {
        Map<String, String> map = new LinkedHashMap<>();
        if (legacyKey != null && !legacyKey.trim().isEmpty()) {
            map.put("legacy-v1", legacyKey.trim());
        }
        if (json != null && !json.trim().isEmpty()) {
            try {
                Map<String, String> configured = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() { });
                for (Map.Entry<String, String> entry : configured.entrySet()) {
                    if (map.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
                        throw new IllegalStateException("secret key ring contains duplicate key id " + entry.getKey());
                    }
                }
            } catch (IllegalStateException duplicate) {
                throw duplicate;
            } catch (Exception invalid) {
                throw new IllegalStateException("secret key ring configuration is invalid");
            }
        }
        return map;
    }

    private static byte[] decodeKey(String encodedKey) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encodedKey.trim());
            if (bytes.length != KEY_BYTES) {
                throw new IllegalStateException("secret encryption key must decode to exactly 32 bytes");
            }
            return bytes;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("secret encryption key must be Base64 encoded", invalid);
        }
    }

    public boolean canEncrypt() {
        return activeKeyId != null;
    }

    public String activeKeyId() {
        if (activeKeyId == null) {
            throw new IllegalStateException("no active secret key id configured");
        }
        return activeKeyId;
    }

    /** Encrypts with the active key and the exact identity AAD. */
    public String encrypt(String scopeType, long scopeId, String secretId, long versionNo,
                          String plaintext) {
        if (activeKeyId == null) {
            throw new IllegalStateException("no active secret key id configured");
        }
        if (plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("secret value must not be empty");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keyring.get(activeKeyId), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(scopeType, scopeId, secretId, versionNo));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(encrypted, 0, payload, iv.length, encrypted.length);
            return "v2:" + activeKeyId + ":"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        } catch (Exception failure) {
            throw new IllegalStateException("secret encryption failed", failure);
        }
    }

    /** Decrypts one exact version; wrong identity, key or ciphertext fails authentication. */
    public String decrypt(String storedValue, String scopeType, long scopeId, String secretId,
                          long versionNo) {
        if (storedValue == null || !storedValue.startsWith("v2:")) {
            throw new IllegalStateException("secret ciphertext is not a v2 envelope");
        }
        String[] parts = storedValue.split(":", -1);
        if (parts.length != 3 || !parts[1].matches(KEY_ID_PATTERN)) {
            throw new IllegalStateException("secret ciphertext format is invalid");
        }
        SecretKeySpec key = keyring.get(parts[1]);
        if (key == null) {
            throw new IllegalStateException("secret ciphertext key is unavailable");
        }
        try {
            byte[] payload = Base64.getUrlDecoder().decode(parts[2]);
            if (payload.length <= IV_BYTES) throw new IllegalArgumentException("ciphertext too short");
            byte[] iv = java.util.Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] encrypted = java.util.Arrays.copyOfRange(payload, IV_BYTES, payload.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(scopeType, scopeId, secretId, versionNo));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new IllegalStateException("secret ciphertext cannot be authenticated", failure);
        }
    }

    /**
     * Independent HMAC digest used for rotation/run binding evidence. It is deterministic for the
     * exact secret version and never reversible; the digest key is the version's own encryption key.
     */
    public String digest(String scopeType, long scopeId, String secretId, long versionNo,
                         String storedValue) {
        String[] parts = storedValue == null ? new String[0] : storedValue.split(":", -1);
        if (parts.length != 3) throw new IllegalStateException("secret ciphertext format is invalid");
        SecretKeySpec key = keyring.get(parts[1]);
        if (key == null) throw new IllegalStateException("secret ciphertext key is unavailable");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            String material = "v2\nS\n" + scopeType + "\n" + scopeId + "\n" + secretId + "\n"
                    + versionNo + "\n" + storedValue;
            byte[] bytes = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(String.format("%02x", b & 255));
            return hex.toString();
        } catch (Exception failure) {
            throw new IllegalStateException("secret digest failed", failure);
        }
    }

    static byte[] aad(String scopeType, long scopeId, String secretId, long versionNo) {
        return ("v2\nS\n" + scopeType + "\n" + scopeId + "\n" + secretId + "\n" + versionNo)
                .getBytes(StandardCharsets.UTF_8);
    }
}
