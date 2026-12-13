package com.sqlmanager.common.driver;

import com.sqlmanager.entity.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.List;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-06 driver import: an administrator-supplied JAR must become usable without touching the
 * application class path, and every rejection must be explicit.
 */
class JdbcDriverStoreTest {

    private Path root;
    private JdbcDriverStore store;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createTempDirectory("jdbc-driver-store");
        store = new JdbcDriverStore(root);
        store.init();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (Files.isDirectory(root)) {
            Files.walk(root).sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    @Test
    void bundledPostgresDriverIsReportedAndNeedsNoImport() {
        JdbcDriverInfo info = store.describe("POSTGRESQL");
        assertEquals(JdbcDriverInfo.STATUS_BUNDLED, info.getStatus());
        assertFalse(info.isDriverImportRequired());
        assertNull(store.find("POSTGRESQL"));
    }

    @Test
    void vendorDriverWithoutBundledJarIsReportedAsMissing() {
        JdbcDriverInfo info = store.describe("GBASE8A");
        assertEquals(JdbcDriverInfo.STATUS_MISSING, info.getStatus());
        assertTrue(info.isDriverImportRequired());
        assertEquals("com.gbase.jdbc.Driver", info.getDriverClass());
        assertNull(store.find("GBASE8A"));
    }

    @Test
    void importedJarBecomesActiveAndSurvivesRestart() throws Exception {
        Path jar = postgresJar();
        long size = Files.size(jar);

        JdbcDriverInfo imported;
        try (InputStream input = Files.newInputStream(jar)) {
            imported = store.importDriver("GBASE8A", "gbase-connector-java.jar", size, input,
                    "org.postgresql.Driver", "jdbc:gbase://{host}:{port}/{database}");
        }
        assertEquals(JdbcDriverInfo.STATUS_IMPORTED, imported.getStatus());
        // 显式传入的驱动类名覆盖注册表默认值，便于厂商实际类名与默认不同的情况。
        assertEquals("org.postgresql.Driver", store.describe("GBASE8A").getDriverClass());
        assertEquals(64, imported.getSha256().length());
        assertTrue(Files.isRegularFile(root.resolve("GBASE8A").resolve("driver.jar")));

        ImportedJdbcDriver handle = store.find("gbase8a");
        assertNotNull(handle, "查找应大小写不敏感");
        assertEquals("jdbc:gbase://db-host:5258/sales",
                handle.buildUrl("db-host", 5258, "sales"));

        // 重启等价：新实例从目录恢复
        JdbcDriverStore restarted = new JdbcDriverStore(root);
        restarted.init();
        ImportedJdbcDriver reloaded = restarted.find("GBASE8A");
        assertNotNull(reloaded, "重启后应重新加载已导入驱动");
        assertEquals(imported.getSha256(), reloaded.getSha256());
        assertEquals(imported.getDriverClass(), reloaded.getDriverClass());
    }

    @Test
    void urlFallsBackToProductRuleWhenTemplateIsBlank() throws Exception {
        Path jar = postgresJar();
        try (InputStream input = Files.newInputStream(jar)) {
            store.importDriver("OSCAR", "oscar-jdbc.jar", Files.size(jar), input,
                    "org.postgresql.Driver", "");
        }
        ImportedJdbcDriver handle = store.find("OSCAR");
        assertNotNull(handle);
        assertTrue(handle.buildUrl("h", 2003, "OSRDB").startsWith("jdbc:oscar://h:2003/OSRDB"));
    }

    @Test
    void removingDriverRestoresMissingStateAndDeletesFiles() throws Exception {
        Path jar = postgresJar();
        try (InputStream input = Files.newInputStream(jar)) {
            store.importDriver("GBASE8S", "gbasedbtjdbc.jar", Files.size(jar),
                    input, "org.postgresql.Driver", null);
        }
        assertTrue(store.removeDriver("GBASE8S"));
        assertNull(store.find("GBASE8S"));
        assertEquals(JdbcDriverInfo.STATUS_MISSING, store.describe("GBASE8S").getStatus());
        assertFalse(Files.exists(root.resolve("GBASE8S")));
    }

    @Test
    void jarWithoutDeclaredDriverClassIsRejected() throws Exception {
        Path empty = Files.createTempFile(root, "not-a-driver-", ".jar");
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(empty))) {
            // an empty jar is enough: the class entry is what matters
        }
        try (InputStream input = Files.newInputStream(empty)) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> store.importDriver("GBASE8A", "empty.jar", Files.size(empty), input,
                            "com.gbase.jdbc.Driver", null));
            assertTrue(error.getMessage().contains("com.gbase.jdbc.Driver"), error.getMessage());
        }
        assertNull(store.find("GBASE8A"), "失败导入不得激活驱动");
    }

    @Test
    void classThatIsNotAJavaSqlDriverIsRejected() throws Exception {
        Path jar = postgresJar();
        try (InputStream input = Files.newInputStream(jar)) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> store.importDriver("GBASE8A", "x.jar", Files.size(jar), input,
                            "org.postgresql.PGConnection", null));
            assertTrue(error.getMessage().contains("java.sql.Driver"), error.getMessage());
        }
    }

    @Test
    void nonJdbcProductsCannotImportJdbcDrivers() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> store.importDriver("MONGODB", "x.jar", 10,
                        new ByteArrayInputStream(new byte[10]), null, null));
        assertTrue(error.getMessage().contains("不是 JDBC 产品"), error.getMessage());
    }

    @Test
    void oversizedDeclaredSizeIsRejectedBeforeReading() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> store.importDriver("GBASE8A", "big.jar", JdbcDriverStore.MAX_DRIVER_BYTES + 1,
                        new ByteArrayInputStream(new byte[0]), null, null));
        assertTrue(error.getMessage().contains("MiB"), error.getMessage());
    }

    @Test
    void illegalDriverClassNameIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> store.importDriver("GBASE8A", "x.jar", 10,
                        new ByteArrayInputStream(new byte[10]), "com.gbase.jdbc.Driver; rm -rf /", null));
    }

    @Test
    void describeAllCoversJdbcProductsOnly() {
        List<JdbcDriverInfo> all = store.describeAll();
        assertFalse(all.isEmpty());
        for (JdbcDriverInfo info : all) {
            assertFalse("MONGODB".equals(info.getDbType()));
            assertFalse("NEO4J".equals(info.getDbType()));
            assertFalse("INFLUXDB".equals(info.getDbType()));
            assertNotNull(info.getStatus());
        }
        assertTrue(all.stream().anyMatch(info -> "GBASE8S".equals(info.getDbType())),
                "GBase 8s 必须出现在驱动管理列表中");
    }

    @Test
    void sharedFrameworksStayOnTheParentClassLoader() {
        assertTrue(DriverClassLoader.isParentFirst("java.sql.Connection"));
        assertTrue(DriverClassLoader.isParentFirst("javax.sql.DataSource"));
        assertTrue(DriverClassLoader.isParentFirst("org.slf4j.Logger"));
        assertTrue(DriverClassLoader.isParentFirst("org.springframework.core.io.DefaultResourceLoader"));
        assertFalse(DriverClassLoader.isParentFirst("com.gbase.jdbc.Driver"));
        assertFalse(DriverClassLoader.isParentFirst("com.oscar.Driver"));
    }

    @Test
    void missingDriverProducesAnActionableSqlException() {
        DataSource dataSource = new DataSource();
        dataSource.setDbType("GBASE8A");
        dataSource.setHost("127.0.0.1");
        dataSource.setPort(5258);
        dataSource.setDbName("db");
        dataSource.setUsername("u");
        SQLException error = assertThrows(SQLException.class,
                () -> com.sqlmanager.common.util.JdbcUtil.getConnection(dataSource, "p", null));
        assertTrue(error.getMessage().contains("驱动管理"), error.getMessage());
        assertTrue(error.getMessage().contains("com.gbase.jdbc.Driver"), error.getMessage());
    }

    /** 用类路径上真实的 PostgreSQL 驱动 JAR 充当上传文件，避免测试依赖厂商介质。 */
    private Path postgresJar() throws Exception {
        CodeSource pg = Class.forName("org.postgresql.Driver").getProtectionDomain().getCodeSource();
        assertNotNull(pg, "测试类路径上应有 PostgreSQL 驱动");
        Path candidate = Paths.get(pg.getLocation().toURI());
        assertTrue(Files.isRegularFile(candidate), "驱动应以 JAR 形式存在: " + candidate);
        return candidate;
    }
}
