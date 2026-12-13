package com.sqlmanager.common.util;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Loads the Hive JDBC driver in an isolated, child-first class loader (DBX-04).
 *
 * <p>Why this exists: {@code org.apache.hive:hive-jdbc:4.0.0:standalone} is the only artifact that
 * contains {@code org.apache.hive.service.cli.HiveSQLException}, but it also bundles 461
 * {@code org.springframework.core.*} classes, 38 {@code org.slf4j.*} classes, 119
 * {@code com.fasterxml.jackson.*} classes and 1776 {@code org.eclipse.jetty.*} classes. Putting it
 * on the application class path shadows Spring Boot's own Spring/slf4j/Jackson and was measured to
 * break 175 backend tests with {@code NoSuchFieldError: logger} and
 * {@code Could not initialize class org.springframework.jdbc.support.SQLErrorCodesFactory}.</p>
 *
 * <p>Therefore the driver jar is <b>not declared as a Maven dependency at all</b> (not even
 * {@code provided}: surefire puts {@code provided} on the test class path and the regression
 * reappeared), copied by {@code maven-dependency-plugin} into {@code target/hive-driver/}, and
 * loaded here through a loader that prefers its own URLs for everything except the JDK and the
 * classes this class needs to hand back ({@link java.sql.Driver}, {@link java.sql.Connection}).
 * The application's Spring and slf4j are never resolved from the Hive jar, and Hive never sees the
 * application's versions.</p>
 *
 * <p>Parent-first is deliberately kept for {@code java.*}, {@code javax.*} and {@code java.sql.*}
 * so that {@link Connection} stays a single type across both loaders; everything else under
 * {@code org.apache.hive}, {@code org.apache.hadoop}, {@code org.springframework},
 * {@code org.slf4j}, {@code com.fasterxml} and {@code org.eclipse} is child-first.</p>
 */
@Slf4j
public final class HiveDriverClassLoader extends URLClassLoader {

    /** Classes that must resolve from the parent so {@link Connection} keeps one identity. */
    private static final String[] PARENT_FIRST_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "org.ietf."
    };

    /**
     * Packages the standalone jar bundles and must therefore shadow for itself.
     *
     * <p>Shared frameworks are deliberately NOT here: {@code org.slf4j}, {@code org.springframework},
     * {@code com.fasterxml}, {@code ch.qos} and {@code org.apache.log4j} resolve parent-first so the
     * JVM has exactly one copy. Letting the child load its own slf4j was measured to fail with
     * {@code LinkageError: loader constraint violation ... org.slf4j.impl.StaticLoggerBinder} — the
     * facade came from the child loader while the binding came from the application loader.</p>
     */
    private static final String[] CHILD_FIRST_PREFIXES = {
            "org.apache.hive.", "org.apache.hadoop.", "org.apache.thrift.",
            "org.apache.curator.", "org.apache.zookeeper.",
            "org.apache.htrace.", "org.apache.parquet.", "org.apache.orc.",
            // Hive 4.0.0 仍引用 commons-collections 3.x
            // (org.apache.commons.collections.map.UnmodifiableMap)。应用类路径只有
            // commons-collections4（包名 collections4.*，不是同一份类），所以 3.x 必须从
            // 隔离目录解析。前缀带尾点，不会误伤 org.apache.commons.collections4.*。
            "org.apache.commons.collections."
    };

    private static final String HIVE_DRIVER_CLASS = "org.apache.hive.jdbc.HiveDriver";

    private static volatile HiveDriverClassLoader instance;

    private HiveDriverClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                loaded = loadWithIsolationPolicy(name);
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    private Class<?> loadWithIsolationPolicy(String name) throws ClassNotFoundException {
        if (isParentFirst(name)) {
            return super.loadClass(name, false);
        }
        if (isChildFirst(name)) {
            try {
                // Look only inside this loader's own URLs: the bundled copy wins for its own
                // packages, which is the whole point of the isolation.
                return findClass(name);
            } catch (ClassNotFoundException notBundled) {
                return super.loadClass(name, false);
            }
        }
        return super.loadClass(name, false);
    }

    private static boolean isParentFirst(String name) {
        for (String prefix : PARENT_FIRST_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isChildFirst(String name) {
        for (String prefix : CHILD_FIRST_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Test seam: exposes the parent-first policy so a regression test can pin it. */
    static boolean isParentFirstForTest(String className) {
        return isParentFirst(className);
    }

    /** Test seam: exposes the child-first policy so a regression test can pin it. */
    static boolean isChildFirstForTest(String className) {
        return isChildFirst(className);
    }

    /**
     * Directory that {@code maven-dependency-plugin} populates at build time. Overridable so a
     * deployment can point at a mounted directory without rebuilding.
     */
    static Path driverDirectory() {
        String configured = System.getProperty("sqlmanager.hive.driverDir");
        if (configured == null || configured.trim().isEmpty()) {
            configured = System.getenv("SQLMANAGER_HIVE_DRIVER_DIR");
        }
        if (configured != null && !configured.trim().isEmpty()) {
            return Paths.get(configured.trim());
        }
        return Paths.get("target", "hive-driver");
    }

    private static HiveDriverClassLoader loader() throws IOException {
        HiveDriverClassLoader local = instance;
        if (local != null) {
            return local;
        }
        synchronized (HiveDriverClassLoader.class) {
            if (instance != null) {
                return instance;
            }
            Path dir = driverDirectory();
            List<URL> urls = new ArrayList<>();
            if (Files.isDirectory(dir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jar")) {
                    for (Path jar : stream) {
                        urls.add(jar.toUri().toURL());
                    }
                }
            }
            if (urls.isEmpty()) {
                throw new IllegalStateException("Hive 驱动目录为空或不存在: " + dir.toAbsolutePath()
                        + "；Hive 需要单独启用 hive 驱动（见 docs/DBX-06-DRIVER-MATRIX.md）");
            }
            log.info("Hive 驱动隔离类加载器已初始化: dir={} jars={}", dir.toAbsolutePath(), urls.size());
            instance = new HiveDriverClassLoader(urls.toArray(new URL[0]),
                    HiveDriverClassLoader.class.getClassLoader());
            return instance;
        }
    }

    /**
     * Opens a Hive connection through the isolated loader.
     *
     * <p>The returned {@link Connection} is a genuine {@code java.sql.Connection} proxy created by
     * the Hive driver inside this loader; it is safe to hand back because {@code java.sql} resolves
     * parent-first.</p>
     */
    public static Connection connect(String url, Properties properties) throws SQLException {
        HiveDriverClassLoader loader;
        try {
            loader = loader();
        } catch (IOException e) {
            throw new SQLException("Hive 驱动隔离类加载器初始化失败: " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            // 驱动目录缺失/为空是部署配置问题，不是非法状态；包成 SQLException 才能被
            // 现有的连接失败处理路径（按 SQLException 分类报错）捕获，而不是冒泡成未检查异常。
            throw new SQLException(e.getMessage(), e);
        }
        try {
            Class<?> driverClass = Class.forName(HIVE_DRIVER_CLASS, true, loader);
            Driver driver = (Driver) driverClass.getDeclaredConstructor().newInstance();
            if (!driver.acceptsURL(url)) {
                throw new SQLException("Hive 驱动不接受该 URL: " + url);
            }
            return driver.connect(url, properties);
        } catch (ReflectiveOperationException e) {
            throw new SQLException("Hive 驱动加载失败: " + e.getMessage(), e);
        } catch (LinkageError e) {
            throw new SQLException("Hive 驱动链接失败（隔离类加载器未覆盖全部依赖）: " + e.getMessage(), e);
        }
    }

    /** True when the driver directory exists and holds at least one jar. */
    public static boolean isDriverAvailable() {
        Path dir = driverDirectory();
        if (!Files.isDirectory(dir)) return false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jar")) {
            return stream.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }
}
