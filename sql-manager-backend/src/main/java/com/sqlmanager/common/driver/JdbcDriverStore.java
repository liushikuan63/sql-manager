package com.sqlmanager.common.driver;

import com.sqlmanager.common.dialect.DatabaseProduct;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Driver;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 外部 JDBC 驱动库（DBX-06）。
 *
 * <p>管理员上传的驱动 JAR 存放在应用数据目录（可用 {@code sqlmanager.driver-dir} 或
 * {@code SQLMANAGER_DRIVER_DIR} 指定），不进入源码仓库与构建产物。每个产品保留一个当前版本；
 * 导入时校验 JAR 内存在声明的驱动类且实现 {@link java.sql.Driver}，随后用隔离 ClassLoader 加载。</p>
 */
@Component
public class JdbcDriverStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcDriverStore.class);

    /** 单个驱动 JAR 上限：64 MiB。 */
    public static final long MAX_DRIVER_BYTES = 64L * 1024 * 1024;

    private static final Set<String> NON_JDBC_PRODUCTS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("MONGODB", "ELASTICSEARCH", "HBASE", "NEO4J", "INFLUXDB")));

    private final Path root;
    private final Map<String, ImportedJdbcDriver> imported = new ConcurrentHashMap<String, ImportedJdbcDriver>();

    @org.springframework.beans.factory.annotation.Autowired
    public JdbcDriverStore(@Value("${sqlmanager.driver-dir:}") String configuredRoot) {
        this(resolveRoot(configuredRoot));
    }

    public JdbcDriverStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }
    private static Path resolveRoot(String configuredRoot) {
        String candidate = configuredRoot;
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = System.getProperty("sqlmanager.driver-dir");
        }
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = System.getenv("SQLMANAGER_DRIVER_DIR");
        }
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = Paths.get("data", "jdbc-drivers").toString();
        }
        return Paths.get(candidate);
    }

    @PostConstruct
    public void init() {
        try {
            Files.createDirectories(root);
            loadExisting();
        } catch (IOException e) {
            log.warn("初始化 JDBC 驱动目录失败: dir={}, {}", root, e.getMessage());
        }
    }

    public Path getRoot() {
        return root;
    }

    /**
     * 导入或替换某个产品的驱动。
     *
     * @param dbType         产品代码
     * @param originalName   上传时的文件名（仅用于展示）
     * @param declaredSize   上传大小（字节，用于提前拒绝超大文件）
     * @param input          驱动内容
     * @param driverClass    驱动类名，空时使用产品注册表中的默认类名
     * @param urlTemplate    可选 URL 模板，支持 {host}/{port}/{database}
     */
    public JdbcDriverInfo importDriver(String dbType, String originalName, long declaredSize,
                                       InputStream input, String driverClass, String urlTemplate) throws IOException {
        DatabaseProduct product = DatabaseProductRegistry.find(dbType);
        if (product == null) {
            throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
        if (NON_JDBC_PRODUCTS.contains(product.getCode())) {
            throw new IllegalArgumentException(product.getCode() + " 不是 JDBC 产品，不能导入 JDBC 驱动");
        }
        if (declaredSize > MAX_DRIVER_BYTES) {
            throw new IllegalArgumentException("驱动 JAR 不能超过 " + (MAX_DRIVER_BYTES / 1024 / 1024) + " MiB");
        }

        String effectiveDriverClass = (driverClass == null || driverClass.trim().isEmpty())
                ? product.getDriverClass() : driverClass.trim();
        validateDriverClass(effectiveDriverClass);
        String safeOriginalName = sanitizeFileName(originalName);
        String normalizedTemplate = urlTemplate == null ? "" : urlTemplate.trim();

        Path temp = Files.createTempFile(root, ".driver-import-", ".jar");
        try {
            long size = copyWithLimit(input, temp);
            if (size == 0) {
                throw new IllegalArgumentException("驱动 JAR 不能为空");
            }
            if (size > MAX_DRIVER_BYTES) {
                throw new IllegalArgumentException("驱动 JAR 不能超过 " + (MAX_DRIVER_BYTES / 1024 / 1024) + " MiB");
            }
            requireDriverClass(temp, effectiveDriverClass);

            String sha256 = sha256(temp);
            String uploadedAt = Instant.now().toString();
            Path productDir = productDir(product.getCode());
            Files.createDirectories(productDir);
            // 已加载的驱动 JAR 在 Windows 上被 ClassLoader 持有，直接覆盖会失败。
            // 先关闭旧加载器，再尝试用固定名覆盖；仍失败时改用带哈希的唯一文件名，
            // 由 driver.properties 的 jarFile 字段指向实际文件，旧文件延迟清理。
            ImportedJdbcDriver previous = imported.remove(product.getCode());
            closeQuietly(previous);
            String jarFileName = installJar(temp, productDir, sha256);
            Path targetJar = productDir.resolve(jarFileName);

            Properties properties = new Properties();
            properties.setProperty("dbType", product.getCode());
            properties.setProperty("driverClass", effectiveDriverClass);
            properties.setProperty("jarFileName", safeOriginalName);
            properties.setProperty("jarFile", jarFileName);
            properties.setProperty("sha256", sha256);
            properties.setProperty("sizeBytes", String.valueOf(size));
            properties.setProperty("uploadedAt", uploadedAt);
            properties.setProperty("urlTemplate", normalizedTemplate);
            Path propsFile = productDir.resolve("driver.properties");
            try (OutputStream output = Files.newOutputStream(propsFile)) {
                properties.store(output, "SQL Manager imported JDBC driver");
            }

            ImportedJdbcDriver replacement = open(product.getCode(), effectiveDriverClass, safeOriginalName,
                    sha256, size, uploadedAt, normalizedTemplate, targetJar);
            imported.put(product.getCode(), replacement);
            deleteStaleJars(productDir, jarFileName);
            log.info("已导入 JDBC 驱动: dbType={}, driverClass={}, jar={}, file={}, sha256={}",
                    product.getCode(), effectiveDriverClass, safeOriginalName, jarFileName, sha256);
            return describe(product.getCode());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 删除某产品当前导入的驱动。 */
    public boolean removeDriver(String dbType) {
        DatabaseProduct product = DatabaseProductRegistry.find(dbType);
        if (product == null) {
            throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
        }
        // 先摘掉元数据：即使文件删除被占用，重启后也不会因残留 driver.properties 复活驱动。
        ImportedJdbcDriver removed = imported.remove(product.getCode());
        closeQuietly(removed);
        Path dir = productDir(product.getCode());
        boolean propsDeleted = false;
        if (Files.isDirectory(dir)) {
            try {
                propsDeleted = Files.deleteIfExists(dir.resolve("driver.properties"));
            } catch (IOException e) {
                log.warn("删除驱动元数据失败: dir={}, {}", dir, e.getMessage());
            }
        }
        boolean filesDeleted = deleteDirectoryQuietly(dir);
        if (!filesDeleted && Files.isDirectory(dir)) {
            // Windows 上已加载的 JAR 可能仍被旧 ClassLoader 持有；文件留给下一次导入或重启后清理。
            log.warn("驱动 JAR 暂时无法删除（文件被占用），已摘除驱动状态，下次导入或重启后清理: dir={}", dir);
        }
        return propsDeleted || filesDeleted || removed != null;
    }

    /** 查找某产品当前导入的驱动；没有导入返回 null。 */
    public ImportedJdbcDriver find(String dbType) {
        if (dbType == null) return null;
        return imported.get(dbType.trim().toUpperCase(Locale.ROOT));
    }

    /** 全部产品的驱动状态（仅 JDBC 产品）。 */
    public List<JdbcDriverInfo> describeAll() {
        List<JdbcDriverInfo> result = new ArrayList<JdbcDriverInfo>();
        for (DatabaseProduct product : DatabaseProductRegistry.all()) {
            if (NON_JDBC_PRODUCTS.contains(product.getCode())) continue;
            result.add(describe(product.getCode()));
        }
        return result;
    }

    public JdbcDriverInfo describe(String dbType) {
        DatabaseProduct product = DatabaseProductRegistry.require(dbType);
        ImportedJdbcDriver handle = imported.get(product.getCode());
        if (handle != null) {
            return new JdbcDriverInfo(product.getCode(), handle.getDriverClass(),
                    JdbcDriverInfo.STATUS_IMPORTED, handle.getJarFileName(), handle.getSha256(),
                    handle.getSizeBytes(), handle.getUploadedAt(), handle.getUrlTemplate(), false);
        }
        boolean bundled = isClassAvailable(product.getDriverClass());
        return new JdbcDriverInfo(product.getCode(), product.getDriverClass(),
                bundled ? JdbcDriverInfo.STATUS_BUNDLED : JdbcDriverInfo.STATUS_MISSING,
                null, null, 0L, null, null, !bundled);
    }

    private void loadExisting() throws IOException {
        List<Path> dirs = new ArrayList<Path>();
        Files.walk(root, 1).filter(Files::isDirectory).forEach(dirs::add);
        for (Path dir : dirs) {
            if (dir.equals(root)) continue;
            Path propsFile = dir.resolve("driver.properties");
            if (!Files.isRegularFile(propsFile)) continue;
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(propsFile)) {
                properties.load(input);
            }
            Path jarFile = dir.resolve(properties.getProperty("jarFile", "driver.jar"));
            if (!Files.isRegularFile(jarFile)) continue;
            try {
                String dbType = properties.getProperty("dbType");
                String driverClass = properties.getProperty("driverClass");
                ImportedJdbcDriver handle = open(dbType, driverClass,
                        properties.getProperty("jarFileName", "driver.jar"),
                        properties.getProperty("sha256", ""),
                        Long.parseLong(properties.getProperty("sizeBytes", "0")),
                        properties.getProperty("uploadedAt", ""),
                        properties.getProperty("urlTemplate", ""),
                        jarFile);
                imported.put(dbType.toUpperCase(Locale.ROOT), handle);
            } catch (Exception e) {
                log.warn("跳过无法加载的 JDBC 驱动: dir={}, {}", dir, e.getMessage());
            }
        }
    }

    private ImportedJdbcDriver open(String dbType, String driverClass, String jarFileName, String sha256,
                                    long sizeBytes, String uploadedAt, String urlTemplate, Path jarFile)
            throws IOException {
        DriverClassLoader loader = new DriverClassLoader(
                new URL[]{jarFile.toUri().toURL()}, JdbcDriverStore.class.getClassLoader());
        try {
            Class<?> type = Class.forName(driverClass, true, loader);
            if (!Driver.class.isAssignableFrom(type)) {
                throw new IllegalArgumentException("驱动类未实现 java.sql.Driver: " + driverClass);
            }
            Driver driver = (Driver) type.newInstance();
            return new ImportedJdbcDriver(dbType.toUpperCase(Locale.ROOT), driverClass, jarFileName,
                    sha256, sizeBytes, uploadedAt, urlTemplate, driver, loader,
                    jarFile.toAbsolutePath().normalize().toString());
        } catch (ClassNotFoundException e) {
            closeQuietly(loader);
            throw new IllegalArgumentException("无法加载驱动类 " + driverClass + ": " + e.getMessage(), e);
        } catch (InstantiationException e) {
            closeQuietly(loader);
            throw new IllegalArgumentException("驱动类无法实例化（需要无参构造）: " + driverClass, e);
        } catch (IllegalAccessException e) {
            closeQuietly(loader);
            throw new IllegalArgumentException("驱动类不可访问: " + driverClass, e);
        } catch (RuntimeException e) {
            closeQuietly(loader);
            throw e;
        }
    }

    private void requireDriverClass(Path jarFile, String driverClass) throws IOException {
        String entryName = driverClass.replace('.', '/') + ".class";
        try (JarFile jar = new JarFile(jarFile.toFile())) {
            JarEntry entry = jar.getJarEntry(entryName);
            if (entry == null) {
                throw new IllegalArgumentException("JAR 中未找到驱动类 " + driverClass + "（缺少 " + entryName + "）");
            }
        }
        try (DriverClassLoader loader = new DriverClassLoader(
                new URL[]{jarFile.toUri().toURL()}, JdbcDriverStore.class.getClassLoader())) {
            Class<?> type = Class.forName(driverClass, false, loader);
            if (!Driver.class.isAssignableFrom(type)) {
                throw new IllegalArgumentException("驱动类未实现 java.sql.Driver: " + driverClass);
            }
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("无法加载驱动类 " + driverClass + ": " + e.getMessage(), e);
        }
    }

    private Path productDir(String dbType) {
        Path dir = root.resolve(dbType.toUpperCase(Locale.ROOT)).normalize();
        if (!dir.startsWith(root)) {
            throw new IllegalArgumentException("非法的驱动目录");
        }
        return dir;
    }

    private boolean isClassAvailable(String className) {
        if (className == null || className.contains(":")) return false;
        try {
            Class.forName(className, false, JdbcDriverStore.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void validateDriverClass(String driverClass) {
        if (!driverClass.matches("[A-Za-z_$][A-Za-z0-9_$.]*")) {
            throw new IllegalArgumentException("驱动类名非法: " + driverClass);
        }
    }

    private static String sanitizeFileName(String originalName) {
        if (originalName == null || originalName.trim().isEmpty()) return "driver.jar";
        String name = Paths.get(originalName).getFileName().toString().trim();
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty()) name = "driver.jar";
        if (!name.toLowerCase(Locale.ROOT).endsWith(".jar")) name = name + ".jar";
        return name;
    }

    private static long copyWithLimit(InputStream input, Path target) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        try (OutputStream output = Files.newOutputStream(target)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_DRIVER_BYTES) {
                    throw new IllegalArgumentException("驱动 JAR 不能超过 " + (MAX_DRIVER_BYTES / 1024 / 1024) + " MiB");
                }
                output.write(buffer, 0, read);
            }
        }
        return total;
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file);
                 DigestInputStream digestInput = new DigestInputStream(input, digest)) {
                byte[] buffer = new byte[8192];
                while (digestInput.read(buffer) != -1) {
                    // consume
                }
            }
            StringBuilder result = new StringBuilder();
            for (byte value : digest.digest()) {
                result.append(String.format("%02x", value));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void closeQuietly(ImportedJdbcDriver driver) {
        if (driver != null && driver.getClassLoader() instanceof java.io.Closeable) {
            try {
                ((java.io.Closeable) driver.getClassLoader()).close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private static void closeQuietly(DriverClassLoader loader) {
        if (loader != null) {
            try {
                loader.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    /**
     * 把临时文件安装成驱动 JAR，返回目录内的实际文件名。
     *
     * <p>优先使用固定的 {@code driver.jar}；Windows 上旧 ClassLoader 可能仍持有该文件，
     * 此时退化为带内容哈希的唯一文件名，避免“替换驱动”直接失败。
     */
    private static String installJar(Path source, Path productDir, String sha256) throws IOException {
        Path fixed = productDir.resolve("driver.jar");
        if (tryMove(source, fixed)) {
            return fixed.getFileName().toString();
        }
        String unique = "driver-" + sha256.substring(0, 12) + ".jar";
        Path target = productDir.resolve(unique);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        return unique;
    }

    private static boolean tryMove(Path source, Path target) {
        Path tempTarget = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.copy(source, tempTarget, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tempTarget, target, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException occupied) {
            try {
                Files.deleteIfExists(tempTarget);
            } catch (IOException ignored) {
                // ignore
            }
            return false;
        }
    }

    /** 清理除当前使用之外的历史驱动 JAR；被占用的文件留到下次启动。 */
    private static void deleteStaleJars(Path productDir, String keep) {
        try (java.util.stream.Stream<Path> files = Files.list(productDir)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .filter(path -> !path.getFileName().toString().equals(keep))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // 文件仍被旧加载器持有，留给下一次导入或重启清理
                        }
                    });
        } catch (IOException ignored) {
            // 目录读取失败不影响本次导入结果
        }
    }

    private static boolean deleteDirectoryQuietly(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        List<Path> files = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.forEach(files::add);
        } catch (IOException e) {
            return false;
        }
        Collections.sort(files, Collections.reverseOrder());
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                return false;
            }
        }
        return true;
    }
}
