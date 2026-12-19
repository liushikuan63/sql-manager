package com.sqlmanager.common.driver;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Properties;

/**
 * 运行期导入的 JDBC 驱动句柄。
 *
 * <p>驱动来自管理员上传的 JAR，不进入应用类路径，由独立 ClassLoader 隔离加载。连接时直接调用
 * {@link Driver#connect(String, Properties)}，避免 DriverManager 的调用方类加载器校验把隔离驱动
 * 过滤掉。</p>
 */
public final class ImportedJdbcDriver {

    private final String dbType;
    private final String driverClass;
    private final String jarFileName;
    private final String sha256;
    private final long sizeBytes;
    private final String uploadedAt;
    private final String urlTemplate;
    private final Driver driver;
    private final ClassLoader classLoader;
    private final String jarPath;

    public ImportedJdbcDriver(String dbType, String driverClass, String jarFileName, String sha256,
                              long sizeBytes, String uploadedAt, String urlTemplate,
                              Driver driver, ClassLoader classLoader) {
        this(dbType, driverClass, jarFileName, sha256, sizeBytes, uploadedAt, urlTemplate, driver, classLoader, null);
    }

    public ImportedJdbcDriver(String dbType, String driverClass, String jarFileName, String sha256,
                              long sizeBytes, String uploadedAt, String urlTemplate,
                              Driver driver, ClassLoader classLoader, String jarPath) {
        this.dbType = dbType;
        this.driverClass = driverClass;
        this.jarFileName = jarFileName;
        this.sha256 = sha256;
        this.sizeBytes = sizeBytes;
        this.uploadedAt = uploadedAt;
        this.urlTemplate = urlTemplate;
        this.driver = driver;
        this.classLoader = classLoader;
        this.jarPath = jarPath;
    }

    public String getDbType() {
        return dbType;
    }

    public String getDriverClass() {
        return driverClass;
    }

    public String getJarFileName() {
        return jarFileName;
    }

    public String getSha256() {
        return sha256;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getUploadedAt() {
        return uploadedAt;
    }

    public String getUrlTemplate() {
        return urlTemplate;
    }

    public ClassLoader getClassLoader() {
        return classLoader;
    }

    public String getJarPath() {
        return jarPath;
    }

    /**
     * 构建 URL：有模板时按 {host}/{port}/{database} 替换；无模板时使用产品内置规则。
     */
    public String buildUrl(String host, int port, String database) {
        if (urlTemplate != null && !urlTemplate.trim().isEmpty()) {
            return urlTemplate.trim()
                    .replace("{host}", host == null ? "" : host)
                    .replace("{port}", String.valueOf(port))
                    .replace("{database}", database == null ? "" : database);
        }
        return com.sqlmanager.common.util.JdbcUtil.buildJdbcUrl(dbType, host, port, database);
    }

    public Connection connect(String url, Properties properties) throws SQLException {
        Connection connection = driver.connect(url, properties);
        if (connection == null) {
            throw new SQLException("导入的驱动 " + driverClass + " 不接受该 JDBC URL: " + url);
        }
        return connection;
    }
}
