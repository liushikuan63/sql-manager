package com.sqlmanager.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(OutputCaptureExtension.class)
class RuntimeManagementConfigurationTest {
    private final RuntimeManagementConfiguration configuration = new RuntimeManagementConfiguration();

    @Test
    void guardAndPoolTargetUseTheSameResolvedDatasourceDefaults() throws Exception {
        DataSourceProperties properties = new DataSourceProperties();
        properties.setUrl("jdbc:h2:mem:resolved-defaults-" + UUID.randomUUID());
        MockEnvironment environment = new MockEnvironment();

        RuntimeManagementConfiguration.ManagementConnectionTarget target = configuration
                .managementConnectionTarget(properties, ManagementDatabasePlatform.H2, environment);

        assertEquals(properties.determineUrl(), target.url);
        assertEquals(properties.determineUsername(), target.username);
        assertEquals(properties.determinePassword(), target.password);
        assertEquals(properties.determineDriverClassName(), target.driverClassName);
        assertNotNull(target.username);
        assertNull(properties.getUsername(), "Exercise resolved defaults, not explicitly duplicated credentials");
        assertNull(properties.getPassword());
        assertNull(properties.getDriverClassName());

        try (RuntimeManagementConfiguration.OwnershipDataSource owned =
                     (RuntimeManagementConfiguration.OwnershipDataSource) configuration.dataSource(
                             properties, target, new RuntimeExecutionGate(5000), environment);
             ManagementInstanceGuard guard = configuration.managementInstanceGuard(properties, target,
                     ManagementDatabasePlatform.H2, new RuntimeExecutionGate(5000),
                     "SINGLE_PROCESS_SMOKE", 2000, 1000, 5000)) {
            HikariDataSource pool = (HikariDataSource) owned.getTargetDataSource();
            assertEquals(target.url, pool.getJdbcUrl());
            assertEquals(target.username, pool.getUsername());
            assertEquals(target.password, pool.getPassword());
            assertEquals(target.driverClassName, pool.getDriverClassName());
            ManagementInstanceGuard.SessionFactory factory = (ManagementInstanceGuard.SessionFactory)
                    ReflectionTestUtils.getField(guard, "factory");
            assertNotNull(factory);
            // Consume the actual configured factory, but never start/acquire/claim an owner or execute SQL.
            try (Connection pooled = pool.getConnection(); ManagementLockSession lockSession = factory.open()) {
                Connection guardConnection = (Connection) ReflectionTestUtils.getField(lockSession, "connection");
                assertNotNull(guardConnection);
                assertEquals(target.url, guardConnection.getMetaData().getURL());
                assertEquals(pooled.getMetaData().getURL(), guardConnection.getMetaData().getURL());
                assertEquals(pooled.getMetaData().getUserName(), guardConnection.getMetaData().getUserName());
                assertEquals(target.username.toUpperCase(java.util.Locale.ROOT), guardConnection.getMetaData().getUserName());
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void rejectsHikariJvmConfigurationFileBeforePoolConstruction(CapturedOutput output) {
        String key = "hikaricp.configurationFile";
        String previous = System.getProperty(key);
        String configPath = "synthetic-hikari-config-path";
        AtomicReference<DefaultListableBeanFactory> observedBeanFactory = new AtomicReference<>();
        AtomicInteger dataSourceInitialized = new AtomicInteger();
        AtomicInteger guardInitialized = new AtomicInteger();
        try {
            System.setProperty(key, configPath);
            new ApplicationContextRunner()
                    .withUserConfiguration(RuntimeManagementConfiguration.class, H2PlatformConfiguration.class)
                    .withPropertyValues("spring.datasource.url=jdbc:h2:mem:jvm-config-preflight")
                    .withInitializer(context -> {
                        DefaultListableBeanFactory beanFactory =
                                (DefaultListableBeanFactory) context.getBeanFactory();
                        observedBeanFactory.set(beanFactory);
                        beanFactory.addBeanPostProcessor(new BeanPostProcessor() {
                            @Override
                            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                                if ("dataSource".equals(beanName)) {
                                    dataSourceInitialized.incrementAndGet();
                                } else if ("managementInstanceGuard".equals(beanName)) {
                                    guardInitialized.incrementAndGet();
                                }
                                return bean;
                            }
                        });
                    })
                    .run(context -> {
                        Throwable rootFailure = context.getStartupFailure();
                        assertNotNull(rootFailure);
                        while (rootFailure.getCause() != null) {
                            rootFailure = rootFailure.getCause();
                        }
                        assertEquals(IllegalStateException.class, rootFailure.getClass());
                        assertEquals("Unsupported Hikari JVM configuration file override", rootFailure.getMessage());
                        assertEquals(0, dataSourceInitialized.get());
                        assertEquals(0, guardInitialized.get());
                        assertNull(observedBeanFactory.get().getSingleton("dataSource"));
                        assertNull(observedBeanFactory.get().getSingleton("managementInstanceGuard"));
                        assertTrue(!output.getAll().contains(configPath));
                    });
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void rejectsLateHikariJvmConfigurationFileBeforePoolConstruction(CapturedOutput output) {
        String key = "hikaricp.configurationFile";
        String previous = System.getProperty(key);
        String configPath = "synthetic-late-hikari-config-path";
        try {
            System.clearProperty(key);
            DataSourceProperties datasourceProperties = properties();
            MockEnvironment environment = new MockEnvironment();
            RuntimeManagementConfiguration.ManagementConnectionTarget target = configuration
                    .managementConnectionTarget(datasourceProperties, ManagementDatabasePlatform.H2, environment);
            System.setProperty(key, configPath);

            IllegalStateException rejected = assertThrows(IllegalStateException.class,
                    () -> configuration.dataSource(datasourceProperties, target,
                            new RuntimeExecutionGate(5000), environment));
            assertEquals("Unsupported Hikari JVM configuration file override", rejected.getMessage());
            assertNull(rejected.getCause());
            assertTrue(!output.getAll().contains(configPath));
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void specificHikariPoolNameOverridesDatasourceDefaultWithoutChangingTarget() {
        DataSourceProperties datasourceProperties = properties();
        datasourceProperties.setName("management-db");
        MockEnvironment environment = environment("pool-name", "specific-management-pool");
        RuntimeManagementConfiguration.ManagementConnectionTarget target = configuration
                .managementConnectionTarget(datasourceProperties, ManagementDatabasePlatform.H2, environment);
        RuntimeManagementConfiguration.OwnershipDataSource owned =
                (RuntimeManagementConfiguration.OwnershipDataSource) configuration.dataSource(
                        datasourceProperties, target, new RuntimeExecutionGate(5000), environment);
        try {
            HikariDataSource pool = (HikariDataSource) owned.getTargetDataSource();
            assertEquals("specific-management-pool", pool.getPoolName());
            assertEquals(target.url, pool.getJdbcUrl());
            assertEquals(target.username, pool.getUsername());
            assertEquals(target.driverClassName, pool.getDriverClassName());
            assertNull(pool.getDataSource());
        } finally {
            owned.close();
        }
    }

    @Test
    void rejectsOverflowingGuardProofIntervalWithoutOpeningDatabase() {
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> configuration.managementInstanceGuard(properties(),
                        configuration.managementConnectionTarget(properties(), ManagementDatabasePlatform.H2,
                                new MockEnvironment()),
                        ManagementDatabasePlatform.H2, new RuntimeExecutionGate(5000),
                        "SINGLE_PROCESS_SMOKE", 2000, Long.MAX_VALUE, 5000));
        assertTrue(rejected.getMessage().contains("proof interval + IO < validity"));
        assertNull(rejected.getCause());
    }

    @Test
    void rejectsHikariConnectionTargetAndSessionOverridesBeforeGuardConstruction() {
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("jdbc-url", "jdbc:h2:mem:other-target");
        overrides.put("jdbcUrl", "jdbc:h2:mem:relaxed-other-target");
        overrides.put("username", "other-user");
        overrides.put("password", "private-password-sentinel");
        overrides.put("driver-class-name", "org.example.OtherDriver");
        overrides.put("data-source-class-name", "org.example.OtherDataSource");
        overrides.put("data-source-j-n-d-i", "jdbc/otherTarget");
        overrides.put("catalog", "other_catalog");
        overrides.put("schema", "other_schema");
        overrides.put("connection-init-sql", "SET SCHEMA other_schema");
        overrides.put("connection-test-query", "SET SCHEMA other_schema");
        overrides.put("data-source-properties[currentSchema]", "other_schema");
        overrides.put("data-source[ jdbcUrl ]", "jdbc:h2:mem:bracket-other-target");
        overrides.put("data-source.jdbc-url", "jdbc:h2:mem:nested-other-target");
        overrides.put("data-source-properties[password]", "nested-password-sentinel");
        overrides.put("data-source[password]", "nested-data-source-password-sentinel");
        overrides.put("data-source", new DriverManagerDataSource(
                "jdbc:h2:mem:object-other-target", "other-user", "object-password-sentinel"));

        for (Map.Entry<String, Object> override : overrides.entrySet()) {
            MockEnvironment environment = environment(
                    override.getKey(), override.getValue());
            IllegalStateException rejected = assertThrows(IllegalStateException.class,
                    () -> configuration.managementConnectionTarget(properties(),
                            ManagementDatabasePlatform.H2, environment), override.getKey());
            assertTrue(rejected.getMessage().contains("spring.datasource.hikari"));
            assertTrue(rejected.getMessage().contains("connection override"));
            assertTrue(!rejected.getMessage().contains(String.valueOf(override.getValue())));
            assertTrue(!rejected.getMessage().contains("object-password-sentinel"));
            assertTrue(!rejected.getMessage().contains("nested-data-source-password-sentinel"));
            assertEquals(null, rejected.getCause());
        }
    }

    @Test
    void rejectsSystemEnvironmentConnectionTargetOverrides() {
        Map<String, Object> environmentVariables = new LinkedHashMap<>();
        environmentVariables.put("SPRING_DATASOURCE_HIKARI_JDBC_URL",
                "jdbc:h2:mem:environment-other-target");
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("hikari-environment", environmentVariables));

        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> configuration.managementConnectionTarget(properties(),
                        ManagementDatabasePlatform.H2, environment));
        assertEquals("Unsupported spring.datasource.hikari connection override: jdbc-url",
                rejected.getMessage());
        assertEquals(null, rejected.getCause());
    }

    @Test
    void rejectsBeforeGuardAndPoolCreationWithoutLoggingDriverOrSecret(CapturedOutput output) {
        AtomicReference<DefaultListableBeanFactory> observedBeanFactory = new AtomicReference<>();
        AtomicInteger dataSourceInitialized = new AtomicInteger();
        AtomicInteger guardInitialized = new AtomicInteger();

        new ApplicationContextRunner()
                .withUserConfiguration(RuntimeManagementConfiguration.class, H2PlatformConfiguration.class)
                .withPropertyValues(
                        "spring.datasource.url=jdbc:h2:mem:context-preflight",
                        "app.management-guard.mode=SINGLE_PROCESS_SMOKE",
                        "spring.datasource.hikari.driver-class-name=org.example.OtherDriver",
                        "spring.datasource.hikari.password=nonSensitiveFixtureCanary")
                .withInitializer(context -> {
                    DefaultListableBeanFactory beanFactory =
                            (DefaultListableBeanFactory) context.getBeanFactory();
                    observedBeanFactory.set(beanFactory);
                    beanFactory.addBeanPostProcessor(new BeanPostProcessor() {
                        @Override
                        public Object postProcessBeforeInitialization(Object bean, String beanName) {
                            if ("dataSource".equals(beanName)) {
                                dataSourceInitialized.incrementAndGet();
                            } else if ("managementInstanceGuard".equals(beanName)) {
                                guardInitialized.incrementAndGet();
                            }
                            return bean;
                        }
                    });
                })
                .run(context -> {
                    Throwable rootFailure = context.getStartupFailure();
                    assertNotNull(rootFailure);
                    while (rootFailure.getCause() != null) {
                        rootFailure = rootFailure.getCause();
                    }
                    assertEquals(IllegalStateException.class, rootFailure.getClass());
                    assertEquals("Unsupported spring.datasource.hikari connection override: driver-class-name",
                            rootFailure.getMessage());
                    assertEquals(0, dataSourceInitialized.get());
                    assertEquals(0, guardInitialized.get());
                    assertNull(observedBeanFactory.get().getSingleton("dataSource"));
                    assertNull(observedBeanFactory.get().getSingleton("managementInstanceGuard"));
                    assertTrue(!output.getAll().contains("org.example.OtherDriver"));
                    assertTrue(!output.getAll().contains("nonSensitiveFixtureCanary"));
                });
    }

    @Test
    void validSmokeModeAllowsHealthyContextWithoutOpeningGuardConnection() {
        AtomicReference<DefaultListableBeanFactory> observedBeanFactory = new AtomicReference<>();
        new ApplicationContextRunner()
                .withUserConfiguration(RuntimeManagementConfiguration.class, H2PlatformConfiguration.class)
                .withPropertyValues(
                        "spring.datasource.url=jdbc:h2:mem:healthy-context-" + UUID.randomUUID(),
                        "app.management-guard.mode=SINGLE_PROCESS_SMOKE")
                .withInitializer(context -> observedBeanFactory.set(
                        (DefaultListableBeanFactory) context.getBeanFactory()))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean("dataSource"));
                    assertNotNull(context.getBean("managementInstanceGuard"));
                    assertNotNull(observedBeanFactory.get().getSingleton("dataSource"));
                    // Context refresh creates a delayed factory; it does not open its guard connection.
                });
    }

    @Test
    void keepsPoolTuningAndCannotRebindConnectionTargetAfterPreflight() {
        MockEnvironment environment = new MockEnvironment();
        DataSourceProperties datasourceProperties = properties();
        datasourceProperties.setName("management-db");
        RuntimeManagementConfiguration.ManagementConnectionTarget target = configuration
                .managementConnectionTarget(datasourceProperties, ManagementDatabasePlatform.H2, environment);

        Map<String, Object> tuning = new LinkedHashMap<>();
        tuning.put("spring.datasource.hikari.maximum-pool-size", "4");
        tuning.put("spring.datasource.hikari.minimum-idle", "0");
        tuning.put("spring.datasource.hikari.connection-timeout", "3000");
        tuning.put("spring.datasource.hikari.idle-timeout", "30000");
        tuning.put("spring.datasource.hikari.jdbcUrl", "jdbc:h2:mem:late-other-target");
        tuning.put("spring.datasource.hikari.data-source", new DriverManagerDataSource(
                "jdbc:h2:mem:late-object-other-target", "late-user", "late-object-secret-sentinel"));
        environment.getPropertySources().addFirst(new MapPropertySource("pool-tuning", tuning));
        Map<String, Object> lateEnvironment = new LinkedHashMap<>();
        lateEnvironment.put("SPRING_DATASOURCE_HIKARI_JDBC_URL",
                "jdbc:h2:mem:late-environment-other-target");
        environment.getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("late-hikari-environment", lateEnvironment));

        RuntimeManagementConfiguration.OwnershipDataSource owned =
                (RuntimeManagementConfiguration.OwnershipDataSource) configuration.dataSource(
                        datasourceProperties, target, new RuntimeExecutionGate(5000), environment);
        try {
            HikariDataSource pool = (HikariDataSource) owned.getTargetDataSource();
            assertEquals("jdbc:h2:mem:shared-target", pool.getJdbcUrl());
            assertEquals("management-db", pool.getPoolName());
            assertNull(pool.getDataSource());
            try (java.sql.Connection connection = pool.getConnection()) {
                assertEquals("jdbc:h2:mem:shared-target", connection.getMetaData().getURL());
            } catch (java.sql.SQLException failure) {
                throw new AssertionError("Expected pool to connect to the shared target", failure);
            }
            assertEquals(4, pool.getMaximumPoolSize());
            assertEquals(0, pool.getMinimumIdle());
            assertEquals(3000, pool.getConnectionTimeout());
            assertEquals(30000, pool.getIdleTimeout());
        } finally {
            owned.close();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class H2PlatformConfiguration {
        @Bean
        ManagementDatabasePlatform managementDatabasePlatform() {
            return ManagementDatabasePlatform.H2;
        }
    }

    private MockEnvironment environment(String key, Object value) {
        MockEnvironment environment = new MockEnvironment();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spring.datasource.hikari." + key, value);
        environment.getPropertySources().addFirst(new MapPropertySource("hikari-override", properties));
        return environment;
    }

    private DataSourceProperties properties() {
        DataSourceProperties properties = new DataSourceProperties();
        properties.setUrl("jdbc:h2:mem:shared-target");
        properties.setUsername("shared-user");
        properties.setPassword("shared-password-sentinel");
        properties.setDriverClassName("org.h2.Driver");
        return properties;
    }
}
