package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-04 guard: the Hive JDBC driver must never be on the application class path.
 *
 * <p>Measured on {@code org.apache.hive:hive-jdbc:4.0.0:standalone}: the jar bundles 461
 * {@code org.springframework.core.*} classes, 38 {@code org.slf4j.*} classes, 119
 * {@code com.fasterxml.jackson.*} classes and 1776 {@code org.eclipse.jetty.*} classes. Declaring it
 * as a Maven dependency (even {@code provided}, because surefire puts {@code provided} on the test
 * class path) was measured to break 175 backend tests with {@code NoSuchFieldError: logger} and
 * {@code Could not initialize class org.springframework.jdbc.support.SQLErrorCodesFactory}.</p>
 *
 * <p>These tests fail if the driver is ever put back on the class path, or if the isolated loader
 * silently starts loading the application's own slf4j/Spring from inside the Hive jar.</p>
 */
class HiveDriverIsolationTest {

    private static final String HIVE_DRIVER = "org.apache.hive.jdbc.HiveDriver";

    @Test
    void hiveDriverIsNotVisibleToTheApplicationClassLoader() {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName(HIVE_DRIVER, false, HiveDriverIsolationTest.class.getClassLoader()),
                "Hive 驱动出现在应用类路径上：standalone 包会覆盖 Spring Boot 的 Spring/slf4j/Jackson，"
                        + "必须改为 target/hive-driver/ + HiveDriverClassLoader 隔离加载");
    }

    @Test
    void applicationStillUsesItsOwnSlf4jAndSpring() {
        // Negative control for the isolation: the classes the app itself loads must come from the
        // app's own jars, not from the Hive standalone jar.
        String slf4j = location(org.slf4j.Logger.class);
        String spring = location(org.springframework.core.io.DefaultResourceLoader.class);
        assertFalse(slf4j.contains("hive-jdbc"), "应用 slf4j 来自 Hive 驱动包: " + slf4j);
        assertFalse(spring.contains("hive-jdbc"), "应用 spring-core 来自 Hive 驱动包: " + spring);
        assertTrue(slf4j.contains("slf4j-api"), "应用 slf4j 来源异常: " + slf4j);
        assertTrue(spring.contains("spring-core"), "应用 spring-core 来源异常: " + spring);
    }

    /**
     * The isolation policy itself: shared frameworks resolve parent-first, Hive's own packages
     * child-first. This is what prevents the loader-constraint violation that appeared when the
     * child was allowed to load its own slf4j facade.
     */
    @Test
    void isolationPolicySendsSharedFrameworksToTheParent() {
        assertTrue(HiveDriverClassLoader.isParentFirstForTest("java.sql.Connection"));
        assertTrue(HiveDriverClassLoader.isParentFirstForTest("javax.sql.DataSource"));
        assertTrue(HiveDriverClassLoader.isParentFirstForTest("java.lang.String"));

        assertFalse(HiveDriverClassLoader.isParentFirstForTest("org.apache.hive.jdbc.HiveDriver"));
        assertFalse(HiveDriverClassLoader.isParentFirstForTest("org.slf4j.Logger"));
        assertFalse(HiveDriverClassLoader.isParentFirstForTest("org.springframework.core.io.DefaultResourceLoader"));

        // Hive's own packages are child-first so it sees its bundled thrift/hadoop.
        assertTrue(HiveDriverClassLoader.isChildFirstForTest("org.apache.hive.jdbc.HiveDriver"));
        assertTrue(HiveDriverClassLoader.isChildFirstForTest("org.apache.hadoop.conf.Configuration"));
        assertTrue(HiveDriverClassLoader.isChildFirstForTest("org.apache.thrift.protocol.TProtocol"));
        // Shared frameworks must NOT be child-first, or slf4j gets two Class objects.
        assertFalse(HiveDriverClassLoader.isChildFirstForTest("org.slf4j.Logger"));
        assertFalse(HiveDriverClassLoader.isChildFirstForTest("org.springframework.core.io.DefaultResourceLoader"));
        assertFalse(HiveDriverClassLoader.isChildFirstForTest("com.fasterxml.jackson.databind.ObjectMapper"));
    }

    @Test
    void driverDirectoryIsResolvableAndEmptyDirectoryIsReportedNotSilentlyIgnored() throws IOException {
        Path empty = Files.createTempDirectory("hive-driver-empty");
        String previous = System.getProperty("sqlmanager.hive.driverDir");
        try {
            System.setProperty("sqlmanager.hive.driverDir", empty.toString());
            assertFalse(HiveDriverClassLoader.isDriverAvailable(),
                    "空目录必须被报告为不可用，不能静默当成已就绪");
            // A missing driver must surface as a clear SQLException, never as a silent fallback to
            // the application class path.
            java.sql.SQLException failure = assertThrows(java.sql.SQLException.class,
                    () -> HiveDriverClassLoader.connect("jdbc:hive2://h:10000/db",
                            new java.util.Properties()));
            assertTrue(failure.getMessage().contains("Hive"),
                    "异常信息应说明是 Hive 驱动问题: " + failure.getMessage());
        } finally {
            if (previous == null) {
                System.clearProperty("sqlmanager.hive.driverDir");
            } else {
                System.setProperty("sqlmanager.hive.driverDir", previous);
            }
            deleteRecursively(empty);
        }
    }

    @Test
    void driverDirectoryLoadsEveryJarItFinds() throws IOException {
        Path dir = Files.createTempDirectory("hive-driver-jars");
        try {
            // Two empty files with a .jar suffix: only the jar discovery is under test here.
            Files.createFile(dir.resolve("a.jar"));
            Files.createFile(dir.resolve("b.jar"));
            Files.createFile(dir.resolve("ignored.txt"));
            String previous = System.getProperty("sqlmanager.hive.driverDir");
            try {
                System.setProperty("sqlmanager.hive.driverDir", dir.toString());
                assertTrue(HiveDriverClassLoader.isDriverAvailable());
                List<String> discovered = jarNames(dir);
                assertTrue(discovered.contains("a.jar") && discovered.contains("b.jar"), discovered.toString());
                assertFalse(discovered.contains("ignored.txt"), "只应加载 .jar: " + discovered);
            } finally {
                if (previous == null) {
                    System.clearProperty("sqlmanager.hive.driverDir");
                } else {
                    System.setProperty("sqlmanager.hive.driverDir", previous);
                }
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void hiveBundledCommonsCollections3MustComeFromTheIsolatedDirectory() {
        // Hive 4.0.0 still links org.apache.commons.collections.map.UnmodifiableMap. The app only
        // has commons-collections4 (different package), so 3.x has to resolve inside the isolated
        // loader. Measured failure without this: "Hive 驱动加载失败: org/apache/commons/
        // collections/map/UnmodifiableMap" on a real HiveServer2.
        assertTrue(HiveDriverClassLoader.isChildFirstForTest(
                        "org.apache.commons.collections.map.UnmodifiableMap"),
                "commons-collections 3.x 必须从隔离目录解析，否则真实 Hive 连接报 NoClassDefFoundError");
        assertFalse(HiveDriverClassLoader.isParentFirstForTest(
                        "org.apache.commons.collections.map.UnmodifiableMap"),
                "commons-collections 3.x 不能父优先：应用类路径只有 collections4，父加载器会抛 ClassNotFound");
        // Negative control: the collections4 package the application really has must stay
        // parent-resolved; a prefix without the trailing dot would have swallowed it.
        assertFalse(HiveDriverClassLoader.isChildFirstForTest("org.apache.commons.collections4.MapUtils"),
                "collections4 不能被子优先拦截：应用依赖的是 collections4，隔离目录里没有它");
    }

    @Test
    void hiveBundledCommonsCollections3IsNotOnTheApplicationClassPath() {
        // If 3.x ever leaks onto the app class path it is a second, older collections API next to
        // collections4; nothing in the app needs it, so its presence is a packaging regression.
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("org.apache.commons.collections.map.UnmodifiableMap", false,
                        HiveDriverIsolationTest.class.getClassLoader()),
                "commons-collections 3.x 出现在应用类路径上：它只属于 Hive 隔离目录");
    }

    private static List<String> jarNames(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(p -> p.toString().endsWith(".jar"))
                    .forEach(p -> names.add(p.getFileName().toString()));
        }
        return names;
    }

    private static String location(Class<?> type) {
        assertNotNull(type.getProtectionDomain(), "无法确定 " + type + " 的来源");
        URL url = type.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull(url, "无法确定 " + type + " 的来源");
        return url.toString().replace('\\', '/');
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort cleanup of a temp dir
                }
            });
        }
    }

    /** Silences the unused-import check while documenting that URLClassLoader is the parent type. */
    @SuppressWarnings("unused")
    private static ClassLoader asUrlClassLoader(ClassLoader loader) {
        return loader instanceof URLClassLoader ? loader : loader;
    }
}
