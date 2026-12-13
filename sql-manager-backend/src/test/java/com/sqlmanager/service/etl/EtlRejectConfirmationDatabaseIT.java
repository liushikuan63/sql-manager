package com.sqlmanager.service.etl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The same physical-file/confirmation cases in private namespaces of two owned database containers. */
class EtlRejectConfirmationDatabaseIT extends EtlRejectConfirmationTest {
    private JdbcTemplate namespaceOwner;
    private String engine,namespace,url,user,credential;
    private boolean namespaceCreated;

    @Override @BeforeEach void initializeSummaryFixture() {
        engine=System.getenv("ETL_REJECT_DB_ENGINE");
        assertTrue("postgresql".equals(engine)||"mysql".equals(engine));
        assertEquals("etl-reject-confirm-01a25237-r1",System.getenv("ETL_REJECT_RUN_LABEL"));
        url=System.getenv("ETL_REJECT_CONFIRM_JDBC_URL");
        String authority="mysql".equals(engine)?"qrc-mysql:3306":"qrc-pg:5432";
        assertNotNull(url);
        assertTrue(url.matches("jdbc:"+engine+"://"+authority+"/metrics_test(?:\\?.*)?"));
        credential=System.getenv("ETL_REJECT_CONFIRM_DB_PASSWORD");
        assertNotNull(credential); assertFalse(credential.isEmpty());
        user="mysql".equals(engine)?"root":"metrics";
        namespaceOwner=new JdbcTemplate(new DriverManagerDataSource(url,user,credential));
        namespace="reject_confirm_"+UUID.randomUUID().toString().replace("-","");
        assertTrue(namespace.matches("reject_confirm_[0-9a-f]{32}"));
        if("mysql".equals(engine)) {
            namespaceOwner.execute("CREATE DATABASE "+namespace);
            namespaceCreated=true;
            url=url.replace("/metrics_test","/"+namespace);
        } else {
            namespaceOwner.execute("CREATE SCHEMA "+namespace);
            namespaceCreated=true;
            url+=(url.contains("?")?"&":"?")+"currentSchema="+namespace;
        }
        DriverManagerDataSource isolated=new DriverManagerDataSource(url,user,credential);
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema-"+engine+".sql")).execute(isolated);
        jdbc=new JdbcTemplate(isolated); store=newStore();
    }

    @Override String confirmationJdbcUrl() { return url; }
    @Override String confirmationJdbcUser() { return user; }
    @Override String confirmationJdbcPassword() { return credential; }

    @AfterEach void removeOnlyThisTestsOwnedNamespace() {
        // A failed or unknown CREATE does not establish ownership; the owned container is the fallback cleanup.
        if(!namespaceCreated||namespaceOwner==null||namespace==null) return;
        assertTrue(namespace.matches("reject_confirm_[0-9a-f]{32}"));
        namespaceOwner.execute("DROP "+("mysql".equals(engine)?"DATABASE ":"SCHEMA ")+namespace
                +("mysql".equals(engine)?"":" CASCADE"));
        namespaceCreated=false;
        assertEquals(0,namespaceOwner.queryForObject("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?",
                Integer.class,namespace));
    }
}
