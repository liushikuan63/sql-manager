package com.sqlmanager.common.security;

import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.DataSourceCredentialReadService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the production credential bean graph to catch Spring wiring cycles. */
class DataSourceCredentialWiringTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues("spring.main.allow-circular-references=false")
            .withBean("dataSource", DriverManagerDataSource.class,
                    () -> new DriverManagerDataSource("jdbc:h2:mem:credential-wiring", "sa", ""))
            .withBean(JdbcTemplate.class, () -> new JdbcTemplate(
                    new DriverManagerDataSource("jdbc:h2:mem:credential-wiring", "sa", "")))
            .withBean(RuntimeExecutionGate.class, () -> new RuntimeExecutionGate(60000))
            .withBean(DataSourcePasswordCipher.class, () -> new DataSourcePasswordCipher(
                    "MDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDA=", java.util.Collections.emptyMap(), true, true))
            .withBean(DataSourceCredentialReadService.class)
            .withBean(DataSourceCredentialResolver.class)
            .withBean(com.sqlmanager.common.driver.JdbcDriverStore.class,
                    () -> new com.sqlmanager.common.driver.JdbcDriverStore(
                            java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"),
                                    "sqlmanager-driver-wiring-test")))
            .withBean(JdbcConnectionFactory.class);

    @Test
    void credentialServicesAndJdbcFactoryAreConstructibleTogether() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DataSourceCredentialReadService.class);
            assertThat(context).hasSingleBean(DataSourceCredentialResolver.class);
            assertThat(context).hasSingleBean(JdbcConnectionFactory.class);
        });
    }
}
