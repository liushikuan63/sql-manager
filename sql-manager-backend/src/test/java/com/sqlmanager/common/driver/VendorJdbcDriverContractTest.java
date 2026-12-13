package com.sqlmanager.common.driver;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 厂商 JDBC 驱动契约测试（可选）。
 *
 * <p>驱动 JAR 属闭源厂商产物，不入仓库。按 {@code SQLMANAGER_VENDOR_DRIVER_DIR}
 * （默认 {@code ../vendor-jdbc-drivers}，即仓库根的 {@code vendor-jdbc-drivers}）查找；缺失时跳过，
 * 存在时用真实驱动断言“导入 → 隔离加载 → URL 契约 → 未导入时给出可操作错误”的完整链路。</p>
 *
 * <p>实测版本：GBase 8s {@code com.gbasedbt:jdbc:3.6.3.32}、神通 OSCAR
 * {@code com.shentongdata:oscarJDBC8:4.1.152}，均取自 Maven 中央仓库。</p>
 */
class VendorJdbcDriverContractTest {

    private static Path vendorDir() {
        String configured = System.getenv("SQLMANAGER_VENDOR_DRIVER_DIR");
        if (configured == null || configured.trim().isEmpty()) {
            configured = System.getProperty("sqlmanager.vendor-driver-dir");
        }
        if (configured == null || configured.trim().isEmpty()) {
            configured = Paths.get("..", "vendor-jdbc-drivers").toString();
        }
        return Paths.get(configured);
    }

    private static Path firstExisting(String... names) {
        Path dir = vendorDir();
        for (String name : names) {
            Path candidate = dir.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    @Test
    void gbase8sVendorDriverAcceptsOnlyTheGbasedbtSubProtocol() throws Exception {
        Path jar = firstExisting("gbasedbtjdbc-3.6.3.32.jar", "gbasedbtjdbc.jar");
        assumeTrue(jar != null, "GBase 8s 厂商驱动未提供，跳过（设置 SQLMANAGER_VENDOR_DRIVER_DIR 后生效）");

        Path root = Files.createTempDirectory("dbx-vendor-g8s");
        JdbcDriverStore store = new JdbcDriverStore(root);
        JdbcDriverInfo info;
        try (InputStream input = Files.newInputStream(jar)) {
            info = store.importDriver("GBASE8S", jar.getFileName().toString(), Files.size(jar),
                    input, null, null);
        }
        assertEquals(JdbcDriverInfo.STATUS_IMPORTED, info.getStatus());
        assertEquals("com.gbasedbt.jdbc.Driver", info.getDriverClass());
        assertFalse(info.isDriverImportRequired());

        ImportedJdbcDriver imported = store.find("GBASE8S");
        assertNotNull(imported);
        Driver driver = instantiate(imported);
        assertTrue(driver.jdbcCompliant(), "GBase 8s 驱动应声明 JDBC 兼容");

        // 关键契约：默认内置 URL 必须被真实驱动接受，否则“导入后仍连不上”。
        String defaultUrl = imported.buildUrl("127.0.0.1", 9088, "testdb");
        assertEquals("jdbc:gbasedbt-sqli://127.0.0.1:9088/testdb", defaultUrl);
        assertTrue(driver.acceptsURL(defaultUrl), "真实驱动必须接受内置 URL: " + defaultUrl);
        assertTrue(driver.acceptsURL(defaultUrl + ":GBASEDBTSERVER=gbase01"),
                "真实驱动必须接受追加 GBASEDBTSERVER 的 URL");

        // 反向对照：早期登记的 gbase8s 子协议必须被驱动拒绝，证明这条断言不是永远为真。
        assertFalse(driver.acceptsURL("jdbc:gbase8s://127.0.0.1:9088/testdb"),
                "真实驱动不接受 gbase8s 子协议");

        // URL 模板可覆盖默认规则，供需要服务器名的部署使用。
        try (InputStream input = Files.newInputStream(jar)) {
            JdbcDriverInfo templated = store.importDriver("GBASE8S", jar.getFileName().toString(),
                    Files.size(jar), input, null,
                    "jdbc:gbasedbt-sqli://{host}:{port}/{database}:GBASEDBTSERVER=gbase01");
            assertEquals("jdbc:gbasedbt-sqli://{host}:{port}/{database}:GBASEDBTSERVER=gbase01",
                    templated.getUrlTemplate());
        }
        assertEquals("jdbc:gbasedbt-sqli://h:9088/db:GBASEDBTSERVER=gbase01",
                store.find("GBASE8S").buildUrl("h", 9088, "db"));

        assertTrue(store.removeDriver("GBASE8S"));
        assertNull(store.find("GBASE8S"));
        assertEquals(JdbcDriverInfo.STATUS_MISSING, store.describe("GBASE8S").getStatus());
    }

    @Test
    void oscarVendorDriverAcceptsTheOscarSubProtocol() throws Exception {
        Path jar = firstExisting("oscarJDBC8-4.1.152.jar", "oscarJDBC8.jar");
        assumeTrue(jar != null, "神通 OSCAR 厂商驱动未提供，跳过（设置 SQLMANAGER_VENDOR_DRIVER_DIR 后生效）");

        Path root = Files.createTempDirectory("dbx-vendor-oscar");
        JdbcDriverStore store = new JdbcDriverStore(root);
        try (InputStream input = Files.newInputStream(jar)) {
            store.importDriver("OSCAR", jar.getFileName().toString(), Files.size(jar), input, null, null);
        }
        assertEquals(JdbcDriverInfo.STATUS_IMPORTED, store.describe("OSCAR").getStatus());
        assertEquals("com.oscar.Driver", store.describe("OSCAR").getDriverClass());

        ImportedJdbcDriver imported = store.find("OSCAR");
        assertNotNull(imported);
        Driver driver = instantiate(imported);
        String defaultUrl = imported.buildUrl("127.0.0.1", 2003, "OSRDB");
        assertTrue(defaultUrl.startsWith("jdbc:oscar://127.0.0.1:2003/OSRDB"),
                "OSCAR 内置 URL 前缀应为 jdbc:oscar: " + defaultUrl);
        assertTrue(driver.acceptsURL(defaultUrl), "真实驱动必须接受内置 URL: " + defaultUrl);

        // 反向对照：GBase 8s 的子协议不能被 OSCAR 驱动接受。
        assertFalse(driver.acceptsURL("jdbc:gbasedbt-sqli://127.0.0.1:2003/OSRDB"));

        assertTrue(store.removeDriver("OSCAR"));
        assertEquals(JdbcDriverInfo.STATUS_MISSING, store.describe("OSCAR").getStatus());
    }

    @Test
    void missingVendorDriverKeepsTheActionableImportHint() {
        Path root = tempRoot();
        JdbcDriverStore store = new JdbcDriverStore(root);
        JdbcDriverInfo info = store.describe("GBASE8S");
        assertEquals(JdbcDriverInfo.STATUS_MISSING, info.getStatus());
        assertTrue(info.isDriverImportRequired());
        assertEquals("com.gbasedbt.jdbc.Driver", info.getDriverClass());
        assertNull(store.find("GBASE8S"));
    }

    private static Driver instantiate(ImportedJdbcDriver imported) throws Exception {
        Class<?> type = Class.forName(imported.getDriverClass(), true, imported.getClassLoader());
        return (Driver) type.newInstance();
    }

    private static Path tempRoot() {
        try {
            return Files.createTempDirectory("dbx-vendor-missing");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
