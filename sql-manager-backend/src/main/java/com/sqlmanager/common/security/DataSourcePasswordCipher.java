package com.sqlmanager.common.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts saved data-source passwords with an externally supplied AES-256 key.
 *
 * <p>The v1 payload is {@code v1:<base64url(iv + ciphertext + tag)>}. A fresh
 * IV is generated for every value so equal passwords never produce equal stored
 * values. Values without the prefix are deliberately treated as legacy plaintext
 * so an existing installation remains readable while operators re-save credentials.
 */
@Component
public class DataSourcePasswordCipher {

    private static final String PREFIX = "v1:";
    private static final String V2_PREFIX = "v2:";
    private static final String KEYRING_PROPERTY = "app.security.secret-encryption-keys";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    /** Current t_data_source.password column capacity. */
    public static final int MAX_STORED_VALUE_LENGTH = 256;
    /**
     * AES-GCM stores a 12-byte IV and a 16-byte tag, then URL-safe Base64 with
     * a three-character version prefix. 161 UTF-8 plaintext bytes produce at
     * most 255 stored characters; 162 would exceed the current column.
     */
    public static final int MAX_PLAINTEXT_UTF8_BYTES = 161;

    private final SecretKeySpec key;
    private final java.util.Map<String, SecretKeySpec> keyring;
    private final boolean v2Enabled;
    private final boolean v2WriteEnabled;
    private final SecureRandom secureRandom = new SecureRandom();

    public DataSourcePasswordCipher(@Value("${app.security.data-source-encryption-key:}") String encodedKey) {
        this(encodedKey, java.util.Collections.emptyMap(), false, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DataSourcePasswordCipher(
            @Value("${app.security.data-source-encryption-key:}") String encodedKey,
            @Value("${app.security.secret-encryption-keys-json:}") String configuredKeysJson,
            @Value("${app.security.schema8-compatible-read:false}") boolean v2Enabled) {
        this(encodedKey, parseKeyring(configuredKeysJson), v2Enabled, true);
    }

    /** Independent fixture/configuration helper for the v2 reader; it never enables encryption writes. */
    public DataSourcePasswordCipher(String encodedKey, java.util.Map<String, String> configuredKeys,
                                    boolean allowV2Read, boolean testMarker) {
        if (encodedKey == null || encodedKey.trim().isEmpty()) {
            throw new IllegalStateException("必须配置 DATA_SOURCE_ENCRYPTION_KEY 才能启动服务");
        }
        this.key = new SecretKeySpec(decodeKey(encodedKey), "AES");
        this.v2Enabled = allowV2Read;
        this.v2WriteEnabled = false;
        java.util.Map<String, SecretKeySpec> parsed = new java.util.HashMap<>();
        parsed.put("legacy-v1", this.key);
        if (configuredKeys != null) for (java.util.Map.Entry<String, String> entry : configuredKeys.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().matches("[A-Za-z0-9_-]{1,32}")
                    || entry.getValue() == null || parsed.putIfAbsent(entry.getKey(),
                    new SecretKeySpec(decodeKey(entry.getValue()), "AES")) != null) {
                throw new IllegalStateException("secret key ring contains invalid or duplicate key id");
            }
        }
        this.keyring = java.util.Collections.unmodifiableMap(parsed);
    }

    private static java.util.Map<String, String> parseKeyring(String json) {
        if (json == null || json.trim().isEmpty()) return java.util.Collections.emptyMap();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, String>>() { });
        } catch (Exception invalid) {
            throw new IllegalStateException("secret key ring configuration is invalid");
        }
    }

    private static byte[] decodeKey(String encodedKey) {
        final byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("加密密钥必须是 Base64 编码的 32 字节密钥", e);
        }
        if (keyBytes.length != KEY_BYTES) {
            throw new IllegalStateException("加密密钥解码后必须恰好为 32 字节");
        }
        return keyBytes;
    }

    public boolean isEncrypted(String value) {
        return value != null && (value.startsWith(PREFIX) || v2Enabled && value.startsWith(V2_PREFIX));
    }

    public String encrypt(String plainText) {
        if (v2WriteEnabled) throw new IllegalStateException("S1 compatibility builds cannot write v2 credentials");
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(encrypted, 0, payload, iv.length, encrypted.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("数据源密码加密失败", e);
        }
    }

    /** S1 read-only v2 reader. It never creates or rotates credentials. */
    public String decrypt(String storedValue) {
        if (storedValue == null || storedValue.isEmpty()) return storedValue;
        if (storedValue.startsWith(V2_PREFIX)) throw new IllegalStateException("v2 credential requires its exact datasource version binding");
        if (!storedValue.startsWith(PREFIX)) return storedValue;
        try {
            byte[] payload = Base64.getUrlDecoder().decode(storedValue.substring(PREFIX.length()));
            if (payload.length <= IV_BYTES) throw new IllegalArgumentException("ciphertext too short");
            byte[] iv = java.util.Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] encrypted = java.util.Arrays.copyOfRange(payload, IV_BYTES, payload.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new IllegalStateException("数据源密码无法解密，请确认密钥未变更且密文完整", failure);
        }
    }

    private String decryptV2(String storedValue, Long datasourceId, Long versionNo) {
        if (!v2Enabled) throw new IllegalStateException("schema8 credential compatibility is disabled");
        String[] parts = storedValue.split(":", -1);
        if (parts.length != 3 || !"v2".equals(parts[0])
                || !parts[1].matches("[A-Za-z0-9_-]{1,32}")
                || datasourceId == null || versionNo == null || datasourceId < 1L || versionNo < 1L) {
            throw new IllegalStateException("v2 credential format or version binding is invalid");
        }
        SecretKeySpec selected = keyring.get(parts[1]);
        if (selected == null) throw new IllegalStateException("v2 credential key is unavailable");
        try {
            byte[] payload = Base64.getUrlDecoder().decode(parts[2]);
            if (payload.length <= IV_BYTES) throw new IllegalArgumentException("ciphertext too short");
            byte[] iv = java.util.Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] encrypted = java.util.Arrays.copyOfRange(payload, IV_BYTES, payload.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, selected, new GCMParameterSpec(TAG_BITS, iv));
            byte[] aad = ("v2\nD\n" + datasourceId + "\n" + versionNo).getBytes(StandardCharsets.UTF_8);
            cipher.updateAAD(aad);
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new IllegalStateException("v2 credential cannot be authenticated", failure);
        }
    }

    /** Uses the exact datasource/version pair already read from the immutable version row. */
    public String decryptVersion(String storedValue, Long datasourceId, Long versionNo) {
        if (storedValue == null || !storedValue.startsWith(V2_PREFIX)) {
            throw new IllegalStateException("versioned datasource credential reference is invalid");
        }
        return decryptV2(storedValue, datasourceId, versionNo);
    }
}
