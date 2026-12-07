package com.sqlmanager.etl.connector.jdbc;

final class JdbcProblem extends Exception {
    final FailureCode code;
    JdbcProblem(FailureCode code) { super(code.name()); this.code = code; }
}
