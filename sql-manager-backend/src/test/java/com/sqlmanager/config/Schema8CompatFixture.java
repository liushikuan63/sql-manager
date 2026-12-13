package com.sqlmanager.config;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.h2.jdbcx.JdbcDataSource;

/** Shared test fixture for schema-8 compatibility databases in S1 tests. */
final class Schema8CompatFixture {

    private Schema8CompatFixture() {
    }

    static JdbcDataSource create() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:s1-v8-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-h2.sql")).execute(dataSource);
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE t_data_source ADD current_credential_version_no BIGINT NULL");
        jdbc.execute("CREATE TABLE t_data_source_credential_version ("
                + "datasource_id BIGINT NOT NULL,version_no BIGINT NOT NULL,key_id VARCHAR(32) NOT NULL,"
                + "cipher_text CLOB NOT NULL,credential_digest VARCHAR(64) NOT NULL,digest_algorithm VARCHAR(32) NOT NULL,"
                + "created_by BIGINT NOT NULL,created_at TIMESTAMP NOT NULL,"
                + "PRIMARY KEY(datasource_id,version_no),UNIQUE(datasource_id,version_no))");
        jdbc.execute("CREATE TABLE t_management_schema_version(scope VARCHAR(64) PRIMARY KEY,"
                + "schema_version INT NOT NULL,minimum_runtime_version INT NOT NULL,validated_at TIMESTAMP NOT NULL)");
        jdbc.update("INSERT INTO t_management_schema_version VALUES('management',8,7,CURRENT_TIMESTAMP)");
        return dataSource;
    }
}
