package com.sqlmanager.etl.connector.jdbc;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * R6-B1 (REQ-03): Loads administrator-imported external JDBC driver JARs inside an isolated
 * URLClassLoader after verifying the JAR file's SHA-256 digest against the sealed START frame.
 */
public final class DynamicJdbcDriverLoader {

    public static final long MAX_DRIVER_BYTES = 64L * 1024 * 1024;
    private static final Pattern VALID_CLASS_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.$]{0,255}$");
    private static final Pattern VALID_SHA256 = Pattern.compile("^[0-9a-f]{64}$");

    private static final Map<String, LoadedDriver> CACHE = new ConcurrentHashMap<>();

    private record LoadedDriver(Driver driver, URLClassLoader classLoader) {
    }

    private DynamicJdbcDriverLoader() {
    }

    public static Connection connect(
            String jarPath,
            String driverClass,
            String expectedSha256,
            String jdbcUrl,
            Properties properties) throws Exception {
        Driver driver = loadDriver(jarPath, driverClass, expectedSha256);
        Connection connection = driver.connect(jdbcUrl, properties);
        if (connection == null) {
            throw new SQLException("ETL_DRIVER_UNSUPPORTED_URL: driver " + driverClass + " returned null for URL");
        }
        return connection;
    }

    public static Driver loadDriver(String jarPath, String driverClass, String expectedSha256) throws Exception {
        if (jarPath == null || jarPath.isBlank()) {
            throw new SecurityException("ETL_DRIVER_UNTRUSTED: missing driverJarPath");
        }
        if (driverClass == null || !VALID_CLASS_NAME.matcher(driverClass).matches()) {
            throw new SecurityException("ETL_DRIVER_UNTRUSTED: invalid driverClass");
        }
        String normalizedSha = expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.ROOT);
        if (!VALID_SHA256.matcher(normalizedSha).matches()) {
            throw new SecurityException("ETL_DRIVER_UNTRUSTED: invalid driverSha256");
        }

        Path path = Paths.get(jarPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IOException("ETL_DRIVER_NOT_FOUND: " + path.getFileName());
        }
        long size = Files.size(path);
        if (size <= 0 || size > MAX_DRIVER_BYTES) {
            throw new SecurityException("ETL_DRIVER_UNTRUSTED: driver JAR size out of bounds");
        }

        String actualSha = computeSha256(path);
        if (!actualSha.equals(normalizedSha)) {
            throw new SecurityException("ETL_DRIVER_UNTRUSTED: SHA-256 mismatch");
        }

        String cacheKey = path + "|" + normalizedSha + "|" + driverClass;
        LoadedDriver cached = CACHE.get(cacheKey);
        if (cached != null) {
            return cached.driver();
        }

        URL jarUrl = path.toUri().toURL();
        URLClassLoader loader = new URLClassLoader(new URL[] { jarUrl }, DynamicJdbcDriverLoader.class.getClassLoader());
        try {
            Class<?> clazz = Class.forName(driverClass, true, loader);
            if (!Driver.class.isAssignableFrom(clazz)) {
                loader.close();
                throw new SecurityException("ETL_DRIVER_UNTRUSTED: class does not implement java.sql.Driver");
            }
            Driver instance = (Driver) clazz.getDeclaredConstructor().newInstance();
            LoadedDriver loaded = new LoadedDriver(instance, loader);
            LoadedDriver existing = CACHE.putIfAbsent(cacheKey, loaded);
            if (existing != null) {
                loader.close();
                return existing.driver();
            }
            return instance;
        } catch (Throwable ex) {
            try {
                loader.close();
            } catch (IOException ignored) {
                // Best-effort cleanup on failed load.
            }
            if (ex instanceof Exception e) {
                throw e;
            }
            throw new RuntimeException(ex);
        }
    }

    public static String computeSha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (InputStream in = Files.newInputStream(file)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    md.update(buf, 0, read);
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Clears cached classloaders and closes them to release JAR file handles. */
    public static void clearCache() {
        for (LoadedDriver loaded : CACHE.values()) {
            try {
                loaded.classLoader().close();
            } catch (IOException ignored) {
                // ignore
            }
        }
        CACHE.clear();
    }
}
