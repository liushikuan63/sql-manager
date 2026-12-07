package com.sqlmanager.common.security;

import com.sqlmanager.common.util.JdbcUtil;
import com.sqlmanager.entity.DataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;

/** Centralizes the transition from stored encrypted credentials to JDBC connections. */
@Component
public class JdbcConnectionFactory {

    private final DataSourcePasswordCipher passwordCipher;
    private final com.sqlmanager.config.RuntimeExecutionGate executionGate;

    public JdbcConnectionFactory(DataSourcePasswordCipher passwordCipher,
                                 com.sqlmanager.config.RuntimeExecutionGate executionGate) {
        this.passwordCipher = passwordCipher;
        this.executionGate = executionGate;
    }

    /** Opens a connection using a password read from persistent storage. */
    public Connection getConnection(DataSource dataSource) throws Exception {
        executionGate.assertOwnershipHeld();
        Connection connection = JdbcUtil.getConnection(dataSource, passwordCipher.decrypt(dataSource.getPassword()));
        return com.sqlmanager.config.OwnershipCheckedJdbc.wrap(connection, executionGate::assertOwnershipHeld);
    }

    /** Opens a transient connection using a password supplied by the current request. */
    public Connection getConnectionWithPlainPassword(DataSource dataSource, String password) throws Exception {
        executionGate.assertReady();
        Connection connection = JdbcUtil.getConnection(dataSource, password);
        return com.sqlmanager.config.OwnershipCheckedJdbc.wrap(connection, executionGate::assertOwnershipHeld);
    }
}
