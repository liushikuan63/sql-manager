package com.sqlmanager.etl.connector.jdbc;

/**
 * EXP-13B: a record source that carries the delete flag of the row just delivered. The executor
 * reads the flag synchronously in the same thread, immediately before consuming that row.
 */
public interface DeleteMarkedSource extends RecordSource {
    boolean markedForDelete();
}
