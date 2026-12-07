package com.sqlmanager.common.security;

import com.sqlmanager.entity.DataSource;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Validates connection descriptors before they are interpolated into JDBC URLs. */
public final class DataSourceInputValidator {

    private static final Set<String> DATABASE_TYPES = new HashSet<>(Arrays.asList(
            "MYSQL", "ORACLE", "POSTGRESQL", "HIGHGO", "SQLSERVER", "DAMENG"));

    private DataSourceInputValidator() {
    }

    public static void validate(DataSource dataSource, boolean passwordRequired) {
        if (dataSource == null) {
            throw new IllegalArgumentException("数据源不能为空");
        }
        dataSource.setName(requireLength(dataSource.getName(), "数据源名称", 128));
        String dbType = requireLength(dataSource.getDbType(), "数据库类型", 32).toUpperCase();
        if (!DATABASE_TYPES.contains(dbType)) {
            throw new IllegalArgumentException("不支持的数据库类型: " + dataSource.getDbType());
        }
        dataSource.setDbType(dbType);
        String host = requireLength(dataSource.getHost(), "主机地址", 128);
        if (containsUnsafeJdbcDelimiter(host)) {
            throw new IllegalArgumentException("主机地址包含不允许的连接字符串分隔符");
        }
        String dbName = requireLength(dataSource.getDbName(), "数据库名", 128);
        if (containsUnsafeJdbcDelimiter(dbName)) {
            throw new IllegalArgumentException("数据库名包含不允许的连接字符串分隔符");
        }
        String username = requireLength(dataSource.getUsername(), "用户名", 64);
        if (containsLineBreak(username)) {
            throw new IllegalArgumentException("用户名不能包含换行符");
        }
        dataSource.setHost(host);
        dataSource.setDbName(dbName);
        dataSource.setUsername(username);
        if (dataSource.getPort() == null || dataSource.getPort() < 1 || dataSource.getPort() > 65535) {
            throw new IllegalArgumentException("端口必须在 1 到 65535 之间");
        }
        validatePassword(dataSource.getPassword(), passwordRequired);
    }

    /** Validates plaintext before it is AES-GCM encrypted for the 256-char DB column. */
    public static void validatePassword(String password, boolean required) {
        if (password == null || password.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("密码不能为空");
            }
            return;
        }
        int byteLength = password.getBytes(StandardCharsets.UTF_8).length;
        if (byteLength > DataSourcePasswordCipher.MAX_PLAINTEXT_UTF8_BYTES) {
            throw new IllegalArgumentException("密码加密后超过数据源字段容量，请控制在 "
                    + DataSourcePasswordCipher.MAX_PLAINTEXT_UTF8_BYTES + " 个 UTF-8 字节以内");
        }
    }

    private static String requireLength(String value, String label, int maxLength) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(label + "不能超过 " + maxLength + " 个字符");
        }
        return trimmed;
    }

    private static boolean containsUnsafeJdbcDelimiter(String value) {
        return containsLineBreak(value) || value.indexOf(';') >= 0 || value.indexOf('?') >= 0
                || value.indexOf('&') >= 0 || value.indexOf('#') >= 0 || value.indexOf('=') >= 0
                || value.indexOf('\\') >= 0 || value.indexOf('/') >= 0 || value.indexOf(' ') >= 0;
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }
}
