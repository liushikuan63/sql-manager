package com.sqlmanager.common.util;

import cn.hutool.crypto.symmetric.AES;

/**
 * AES 加解密工具类
 * 用于数据源密码的加密存储和解密读取
 */
public class AESUtil {

    /** 密钥（16字节），生产环境应从配置文件或密钥管理系统读取 */
    private static final String KEY = "SqlMgr@2024Key";

    private static final AES aes = new AES(KEY.getBytes());

    /**
     * AES 加密
     * @param plainText 明文
     * @return 加密后的十六进制字符串
     */
    public static String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        return aes.encryptHex(plainText);
    }

    /**
     * AES 解密
     * @param cipherText 加密后的十六进制字符串
     * @return 解密后的明文
     */
    public static String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isEmpty()) {
            return cipherText;
        }
        return aes.decryptStr(cipherText);
    }
}
