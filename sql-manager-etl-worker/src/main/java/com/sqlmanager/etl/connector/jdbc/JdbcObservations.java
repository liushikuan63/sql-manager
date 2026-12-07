package com.sqlmanager.etl.connector.jdbc;

/** Run-owned observations of actual work. Batch confirmation never asserts transaction commit. */
public interface JdbcObservations {
    JdbcObservations NONE = new JdbcObservations() { };
    enum Stage { SOURCE, MAP, SINK, OTHER }
    default void sourceOutput() { }
    default void mappingInput() { }
    default void mappingOutput() { }
    default void sinkInput() { }
    default void sinkOutput(long count) { }
    default void failed(Stage stage, FailureCode code) { }
}
