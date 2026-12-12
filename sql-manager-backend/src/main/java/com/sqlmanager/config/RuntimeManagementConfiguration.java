package com.sqlmanager.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Configuration
@EnableConfigurationProperties(DataSourceProperties.class)
public class RuntimeManagementConfiguration {
    @Bean
    public RuntimeExecutionGate runtimeExecutionGate(
            @Value("${app.management-guard.proof-validity-ms:5000}") long validity) {
        return new RuntimeExecutionGate(validity);
    }

    @Bean
    public ManagementConnectionTarget managementConnectionTarget(DataSourceProperties properties,
            ManagementDatabasePlatform platform, Environment environment) {
        String url = properties.determineUrl();
        ManagementDatabaseConfiguration.validateDataSourceUrl(platform, url);
        validateHikariJvmConfigurationFile();
        validateHikariConnectionOverrides(environment);
        return new ManagementConnectionTarget(url, properties.determineUsername(),
                properties.determinePassword(), properties.determineDriverClassName());
    }

    @Bean
    public ManagementInstanceGuard managementInstanceGuard(DataSourceProperties properties,
            ManagementConnectionTarget target, ManagementDatabasePlatform platform, RuntimeExecutionGate gate,
            @Value("${app.management-guard.mode:GUARDED}") String mode,
            @Value("${app.management-guard.io-timeout-ms:2000}") int ioTimeout,
            @Value("${app.management-guard.proof-interval-ms:1000}") long interval,
            @Value("${app.management-guard.proof-validity-ms:5000}") long validity) {
        if (ioTimeout < 1000 || ioTimeout > 10000 || interval < 100
                || validity <= 0 || validity > 60000L || ioTimeout >= validity
                || interval >= validity - ioTimeout) {
            throw new IllegalArgumentException("Management guard requires 1000..10000 ms bounded IO and proof interval + IO < validity <= 60000 ms");
        }
        if (platform == ManagementDatabasePlatform.H2 ? !"SINGLE_PROCESS_SMOKE".equals(mode) : !"GUARDED".equals(mode)) {
            throw new IllegalArgumentException("H2 requires explicit APP_MANAGEMENT_GUARD_MODE=SINGLE_PROCESS_SMOKE "
                    + "(no production/multi-process protection); PostgreSQL/MySQL require GUARDED");
        }
        return new ManagementInstanceGuard(gate, () -> ManagementLockSession.open(platform, mode,
                target.url, target.username, target.password, ioTimeout), interval);
    }

    /** The lock session bypasses this pool; every pooled business SQL statement remains gated. */
    @Bean(destroyMethod = "close")
    public DataSource dataSource(DataSourceProperties properties, ManagementConnectionTarget target,
            RuntimeExecutionGate gate, Environment environment) {
        validateHikariJvmConfigurationFile();
        HikariDataSource pool = new HikariDataSource();
        if (properties.getName() != null && !properties.getName().trim().isEmpty()) {
            pool.setPoolName(properties.getName());
        }
        pool.setJdbcUrl(target.url);
        pool.setUsername(target.username);
        pool.setPassword(target.password);
        pool.setDriverClassName(target.driverClassName);
        bindHikariPoolTuning(environment, pool);
        return new OwnershipDataSource(pool, gate);
    }

    private static void validateHikariJvmConfigurationFile() {
        if (System.getProperty("hikaricp.configurationFile") != null) {
            throw new IllegalStateException("Unsupported Hikari JVM configuration file override");
        }
    }

    private static void validateHikariConnectionOverrides(Environment environment) {
        String environmentPrefix = "springdatasourcehikari";
        if (environment instanceof ConfigurableEnvironment) {
            for (PropertySource<?> source : ((ConfigurableEnvironment) environment).getPropertySources()) {
                if (!(source instanceof EnumerablePropertySource)) {
                    continue;
                }
                EnumerablePropertySource<?> enumerable = (EnumerablePropertySource<?>) source;
                for (String propertyName : enumerable.getPropertyNames()) {
                    String normalized = normalizeEnvironmentPropertyName(propertyName);
                    if (normalized.startsWith(environmentPrefix)
                            && normalized.length() > environmentPrefix.length()) {
                        String suffix = normalized.substring(environmentPrefix.length());
                        if (isConnectionOverride(suffix)) {
                            reject(true, safeOverrideName(suffix));
                        }
                    }
                }
            }
        }

        Map<String, Object> settings = Binder.get(environment)
                .bind("spring.datasource.hikari", Bindable.mapOf(String.class, Object.class))
                .orElse(java.util.Collections.<String, Object>emptyMap());
        for (String key : settings.keySet()) {
            String normalized = normalizePropertyName(key);
            if (isConnectionOverride(normalized)) {
                reject(true, safeOverrideName(normalized));
            }
        }
    }

    private static String normalizeEnvironmentPropertyName(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** Bind only pool tuning after the shared JDBC target has been fixed. */
    private static void bindHikariPoolTuning(Environment environment, HikariDataSource pool) {
        List<ConfigurationPropertySource> safeSources = new ArrayList<>();
        for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
            safeSources.add(source.filter(name -> !isConnectionOverrideName(name)));
        }
        Binder binder = new Binder(safeSources, new PropertySourcesPlaceholdersResolver(environment));
        binder.bind("spring.datasource.hikari", Bindable.ofInstance(pool));
    }

    private static boolean isConnectionOverrideName(ConfigurationPropertyName name) {
        String normalized = normalizePropertyName(name.toString());
        String prefix = "spring.datasource.hikari.";
        return normalized.startsWith(prefix) && isConnectionOverride(normalized.substring(prefix.length()));
    }

    private static boolean isConnectionOverride(String normalized) {
        return normalized.equals("jdbcurl")
                || normalized.equals("username")
                || normalized.equals("password")
                || normalized.equals("driverclassname")
                || normalized.equals("datasourceclassname")
                || normalized.equals("datasourcejndi")
                || normalized.startsWith("datasource")
                || normalized.equals("catalog")
                || normalized.equals("schema")
                || normalized.equals("connectioninitsql")
                || normalized.equals("connectiontestquery");
    }

    private static String normalizePropertyName(String name) {
        return name.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    private static String safeOverrideName(String normalized) {
        if (normalized.equals("datasourceclassname")) { return "data-source-class-name"; }
        if (normalized.equals("datasourcejndi")) { return "data-source-jndi"; }
        if (normalized.startsWith("datasourceproperties")) { return "data-source-properties"; }
        if (normalized.startsWith("datasource")) { return "data-source"; }
        if (normalized.equals("jdbcurl")) { return "jdbc-url"; }
        if (normalized.equals("driverclassname")) { return "driver-class-name"; }
        if (normalized.equals("connectioninitsql")) { return "connection-init-sql"; }
        if (normalized.equals("connectiontestquery")) { return "connection-test-query"; }
        return normalized;
    }

    private static void reject(boolean invalid, String key) {
        if (invalid) { throw new IllegalStateException("Unsupported spring.datasource.hikari connection override: " + key); }
    }

    public static final class ManagementConnectionTarget {
        final String url;
        final String username;
        final String password;
        final String driverClassName;

        ManagementConnectionTarget(String url, String username, String password, String driverClassName) {
            this.url = url;
            this.username = username;
            this.password = password;
            this.driverClassName = driverClassName;
        }
    }

    @Bean
    public ManagementSchemaManager managementSchemaManager(DataSource dataSource, RuntimeExecutionGate gate,
            @Value("${app.schema-migration.enabled:false}") boolean migrate,
            @Value("${app.security.schema8-compatible-read:false}") boolean schema8CompatibleRead) {
        return new ManagementSchemaManager(dataSource, gate, migrate, schema8CompatibleRead);
    }

    static final class OwnershipDataSource extends DelegatingDataSource implements AutoCloseable {
        private final HikariDataSource pool;
        private final RuntimeExecutionGate gate;
        OwnershipDataSource(HikariDataSource pool, RuntimeExecutionGate gate) {
            super(pool);
            this.pool = pool;
            this.gate = gate;
        }
        @Override public Connection getConnection() throws SQLException {
            gate.assertOwnershipHeld();
            return OwnershipCheckedJdbc.wrap(pool.getConnection(), gate::assertOwnershipHeld);
        }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            gate.assertOwnershipHeld();
            return OwnershipCheckedJdbc.wrap(pool.getConnection(username, password), gate::assertOwnershipHeld);
        }
        @Override public <T> T unwrap(Class<T> type) throws SQLException {
            if (type.isInstance(this)) { return type.cast(this); }
            throw new SQLException("unwrapping the management ownership gate is not supported");
        }
        @Override public boolean isWrapperFor(Class<?> type) { return type.isInstance(this); }
        @PreDestroy @Override public void close() { pool.close(); }
    }
}
