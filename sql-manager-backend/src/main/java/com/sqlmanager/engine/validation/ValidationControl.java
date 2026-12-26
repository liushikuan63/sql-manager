package com.sqlmanager.engine.validation;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/** Per-job cancellation/deadline shared by every statement and cursor, including metadata queries.
 * A cancelled worker retains its task claim until JDBC resources have actually closed. */
public final class ValidationControl {
    private final Set<Statement> statements = ConcurrentHashMap.newKeySet();
    private final LongSupplier nanoTime;
    private final long deadlineNanos;
    private final int queryTimeoutSeconds;
    private volatile String cancellationKey;

    public ValidationControl(long timeoutMs, int queryTimeoutSeconds) {
        this(timeoutMs, queryTimeoutSeconds, System::nanoTime);
    }

    public ValidationControl(long timeoutMs, int queryTimeoutSeconds, LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.deadlineNanos = nanoTime.getAsLong() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public String cancellationKey() { return cancellationKey; }
    public boolean expired() { return nanoTime.getAsLong() >= deadlineNanos; }
    public void requestCancel(String key) { if (cancellationKey == null) cancellationKey = key; }

    public void cancelStatements() {
        for (Statement statement : statements) {
            try { statement.cancel(); } catch (SQLException ignored) { /* deadline still applies */ }
        }
    }

    public void check() throws SQLException {
        if (expired()) requestCancel("validation.timeout");
        if (cancellationKey != null || Thread.currentThread().isInterrupted()) {
            throw new SQLTimeoutException(cancellationKey == null ? "validation.cancelled" : cancellationKey);
        }
    }

    public Connection wrap(Connection connection, Executor networkExecutor) throws SQLException {
        check();
        // Failure to install a network bound fails closed rather than accepting an unbounded job.
        long remainingMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoTime.getAsLong()));
        connection.setNetworkTimeout(networkExecutor, (int) Math.min(Integer.MAX_VALUE, remainingMs));
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if (!"close".equals(method.getName()) && !"isClosed".equals(method.getName())) check();
                    Object value = invoke(connection, method, args);
                    if (value instanceof Statement) return wrapStatement((Statement) value);
                    return value;
                });
    }

    private Statement wrapStatement(Statement statement) throws SQLException {
        try { statement.setQueryTimeout(Math.max(1, queryTimeoutSeconds)); }
        catch (SQLException failure) { try { statement.close(); } catch (SQLException ignored) { } throw failure; }
        statements.add(statement);
        Class<?> contract = statement instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
        return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{contract},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("close".equals(name)) {
                        try { return invoke(statement, method, args); }
                        finally { statements.remove(statement); }
                    }
                    if (!"cancel".equals(name) && !"isClosed".equals(name)) check();
                    Object value = invoke(statement, method, args);
                    return value instanceof ResultSet ? wrapResultSet((ResultSet) value) : value;
                });
    }

    private ResultSet wrapResultSet(ResultSet resultSet) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    if (!"close".equals(method.getName()) && !"isClosed".equals(method.getName())) check();
                    return invoke(resultSet, method, args);
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
}
