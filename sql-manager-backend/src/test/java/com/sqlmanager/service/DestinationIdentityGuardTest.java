package com.sqlmanager.service;

import com.sqlmanager.entity.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DestinationIdentityGuardTest {

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void fingerprintNormalizesAliasesWithoutIncludingCredentials() {
        DataSource localhost = dataSource("postgres", "localhost", 5432, " app ", "alice", "secret-a");
        DataSource loopback = dataSource("PG", "[::1]", 5432, "APP", "bob", "secret-b");
        DataSource highGo = dataSource("HIGHGO", "127.0.0.1", 5432, "app", "carol", "secret-c");

        assertEquals(DestinationIdentityGuard.fingerprint(localhost),
                DestinationIdentityGuard.fingerprint(loopback));
        assertEquals(DestinationIdentityGuard.fingerprint(localhost),
                DestinationIdentityGuard.fingerprint(highGo));
        assertTrue(DestinationIdentityGuard.isSameTarget(localhost, loopback));
        assertFalse(DestinationIdentityGuard.fingerprint(localhost).contains("alice"));
        assertFalse(DestinationIdentityGuard.fingerprint(localhost).contains("secret-a"));
    }

    @Test
    void fingerprintSeparatesPhysicalPortAndDatabaseForDatabaseScopedDialects() {
        DataSource baseline = dataSource("POSTGRESQL", "db.example", 5432,
                "orders", "root", "ignored");

        assertNotEquals(DestinationIdentityGuard.fingerprint(baseline),
                DestinationIdentityGuard.fingerprint(
                        dataSource("POSTGRESQL", "db.example", 5433,
                                "orders", "root", "ignored")));
        assertNotEquals(DestinationIdentityGuard.fingerprint(baseline),
                DestinationIdentityGuard.fingerprint(
                        dataSource("POSTGRESQL", "db.example", 5432,
                                "archive", "root", "ignored")));
    }

    @Test
    void mysqlUsesServerScopeBecauseExplicitSchemasCanCrossDefaultDatabases() {
        DataSource baseline = dataSource("MYSQL", "db.example", 3306, "orders", "root", "ignored");

        assertNotEquals(DestinationIdentityGuard.fingerprint(baseline),
                DestinationIdentityGuard.fingerprint(
                        dataSource("MYSQL", "db.example", 3307, "orders", "root", "ignored")));
        assertEquals(DestinationIdentityGuard.fingerprint(baseline),
                DestinationIdentityGuard.fingerprint(
                        dataSource("MYSQL", "db.example", 3306, "archive", "root", "ignored")));
    }

    @Test
    void releaseAfterTransactionIsIdempotentAndDefersUnlock() throws Exception {
        DataSource target = dataSource("MSSQL", "127.0.0.1", 1433, "warehouse", "sa", "ignored");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch contenderStarted = new CountDownLatch(1);
        try (DestinationIdentityGuard.Lease lease = DestinationIdentityGuard.acquire(target)) {
            TransactionSynchronizationManager.initSynchronization();
            lease.releaseAfterTransaction();
            lease.releaseAfterTransaction();

            List<TransactionSynchronization> synchronizations =
                    TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, synchronizations.size());

            Future<Boolean> contender = executor.submit(() -> {
                contenderStarted.countDown();
                try (DestinationIdentityGuard.Lease ignored = DestinationIdentityGuard.acquire(target)) {
                    return true;
                }
            });
            assertTrue(contenderStarted.await(1, TimeUnit.SECONDS));
            assertFalse(contender.isDone());

            synchronizations.get(0).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            assertTrue(contender.get(2, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    private DataSource dataSource(String dbType, String host, int port, String dbName,
                                  String username, String password) {
        DataSource dataSource = new DataSource();
        dataSource.setDbType(dbType);
        dataSource.setHost(host);
        dataSource.setPort(port);
        dataSource.setDbName(dbName);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        return dataSource;
    }
}
