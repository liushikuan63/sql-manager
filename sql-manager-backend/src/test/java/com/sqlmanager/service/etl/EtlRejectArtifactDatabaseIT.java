package com.sqlmanager.service.etl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Inherit every store test. Each test gets its own namespace in a newly owned local container. */
class EtlRejectArtifactDatabaseIT extends EtlRejectArtifactStoreTest {
    private JdbcTemplate namespaceOwner;
    private String engine, namespace;

    @Override @BeforeEach void initializeSummaryFixture() {
        engine = System.getenv("ETL_REJECT_DB_ENGINE");
        assertTrue("postgresql".equals(engine) || "mysql".equals(engine));
        assertEquals("etl-reject-storage-01a25237-r1",System.getenv("ETL_REJECT_RUN_LABEL"));
        String url = System.getenv("ETL_METRICS_" + ("mysql".equals(engine)?"MYSQL":"PG") + "_URL");
        assertNotNull(url); assertTrue(url.matches("jdbc:" + engine + "://127\\.0\\.0\\.1:[0-9]{2,5}/metrics_test(?:\\?.*)?"));
        String credential = System.getenv("ETL_METRICS_DB_PASSWORD"); assertNotNull(credential);
        String user = "mysql".equals(engine)?"root":"metrics";
        namespaceOwner = new JdbcTemplate(new DriverManagerDataSource(url,user,credential));
        namespace = "reject_store_" + UUID.randomUUID().toString().replace("-","");
        assertTrue(namespace.matches("reject_store_[0-9a-f]{32}"));
        if ("mysql".equals(engine)) {
            namespaceOwner.execute("CREATE DATABASE " + namespace);
            url = url.replace("/metrics_test","/" + namespace);
        } else {
            namespaceOwner.execute("CREATE SCHEMA " + namespace);
            url += (url.contains("?")?"&":"?") + "currentSchema=" + namespace;
        }
        DriverManagerDataSource isolated = new DriverManagerDataSource(url,user,credential);
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-" + engine + ".sql")).execute(isolated);
        jdbc = new JdbcTemplate(isolated); store = newStore();
    }

    @AfterEach void dropOnlyTheExactNamespaceCreatedByThisTest() {
        if (namespaceOwner == null || namespace == null) return;
        assertTrue(namespace.matches("reject_store_[0-9a-f]{32}"));
        namespaceOwner.execute("DROP " + ("mysql".equals(engine)?"DATABASE ":"SCHEMA ") + namespace + ("mysql".equals(engine)?"":" CASCADE"));
        assertEquals(0,namespaceOwner.queryForObject("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?",Integer.class,namespace));
    }
}
