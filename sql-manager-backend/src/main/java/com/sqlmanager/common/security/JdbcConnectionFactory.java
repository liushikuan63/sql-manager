package com.sqlmanager.common.security;

import com.sqlmanager.common.driver.JdbcDriverStore;
import com.sqlmanager.common.driver.ImportedJdbcDriver;
import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;

/** Centralizes the transition from stored encrypted credentials to JDBC connections. */
@Component
public class JdbcConnectionFactory {

    private final DataSourceCredentialResolver credentials;
    private final com.sqlmanager.config.RuntimeExecutionGate executionGate;
    private final JdbcDriverStore driverStore;

    public JdbcConnectionFactory(DataSourceCredentialResolver credentials,
                                 com.sqlmanager.config.RuntimeExecutionGate executionGate,
                                 JdbcDriverStore driverStore) {
        this.credentials = credentials;
        this.executionGate = executionGate;
        this.driverStore = driverStore;
    }

    /** Opens a connection using a password read from persistent storage. */
    public Connection getConnection(DataSource dataSource) throws Exception {
        executionGate.assertOwnershipHeld();
        Connection connection = JdbcUtil.getConnection(dataSource, credentials.password(dataSource),
                driverStore == null ? null : driverStore.find(dataSource.getDbType()));
        return com.sqlmanager.config.OwnershipCheckedJdbc.wrap(connection, executionGate::assertOwnershipHeld);
    }

    /** Opens a transient connection using a password supplied by the current request. */
    public Connection getConnectionWithPlainPassword(DataSource dataSource, String password) throws Exception {
        executionGate.assertReady();
        Connection connection = JdbcUtil.getConnection(dataSource, password,
                driverStore == null ? null : driverStore.find(dataSource.getDbType()));
        return com.sqlmanager.config.OwnershipCheckedJdbc.wrap(connection, executionGate::assertOwnershipHeld);
    }
}
