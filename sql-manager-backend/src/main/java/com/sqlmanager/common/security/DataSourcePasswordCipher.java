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
    private final SecureRandom secureRandom = new SecureRandom();

    public DataSourcePasswordCipher(
            @Value("${app.security.data-source-encryption-key:}") String encodedKey) {
        if (encodedKey == null || encodedKey.trim().isEmpty()) {
            throw new IllegalStateException("必须配置 DATA_SOURCE_ENCRYPTION_KEY 才能启动服务");
        }
        final byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("DATA_SOURCE_ENCRYPTION_KEY 必须是 Base64 编码的 32 字节密钥", e);
        }
        if (keyBytes.length != KEY_BYTES) {
            throw new IllegalStateException("DATA_SOURCE_ENCRYPTION_KEY 解码后必须恰好为 32 字节");
        }
        this.key = new SecretKeySpec(keyBytes, "AES");
    }

    public boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String encrypt(String plainText) {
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

    public String decrypt(String storedValue) {
        if (storedValue == null || storedValue.isEmpty() || !isEncrypted(storedValue)) {
            return storedValue;
        }
        try {
            byte[] payload = Base64.getUrlDecoder().decode(storedValue.substring(PREFIX.length()));
            if (payload.length <= IV_BYTES) {
                throw new IllegalArgumentException("密文长度无效");
            }
            byte[] iv = new byte[IV_BYTES];
            byte[] encrypted = new byte[payload.length - IV_BYTES];
            System.arraycopy(payload, 0, iv, 0, IV_BYTES);
            System.arraycopy(payload, IV_BYTES, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("数据源密码无法解密，请确认密钥未变更且密文完整", e);
        }
    }
}
