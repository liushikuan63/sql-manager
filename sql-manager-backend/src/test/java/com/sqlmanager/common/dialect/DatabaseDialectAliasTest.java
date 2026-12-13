package com.sqlmanager.common.dialect;

import com.sqlmanager.engine.ddl.DDLGenerator;
import com.sqlmanager.engine.ddl.DDLGeneratorFactory;
import com.sqlmanager.engine.ddl.MySQLDDLGenerator;
import com.sqlmanager.engine.ddl.PostgreSQLDDLGenerator;
import com.sqlmanager.engine.metadata.MetadataExtractor;
import com.sqlmanager.engine.metadata.MetadataExtractorFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** DBX-06: factory aliases reuse a declared family instead of falling through to unsupported. */
class DatabaseDialectAliasTest {

    @Test
    void metadataFactoryReusesPostgresAndMySqlFamilyExtractors() {
        MetadataExtractorFactory factory = new MetadataExtractorFactory();
        MetadataExtractor postgres = mock(MetadataExtractor.class);
        MetadataExtractor mysql = mock(MetadataExtractor.class);
        when(postgres.getDbType()).thenReturn("POSTGRESQL");
        when(mysql.getDbType()).thenReturn("MYSQL");
        ReflectionTestUtils.setField(factory, "extractors", Arrays.asList(postgres, mysql));

        factory.init();

        assertSame(postgres, factory.getExtractor("KINGBASE"));
        assertSame(postgres, factory.getExtractor("OPENGAUSS"));
        assertSame(mysql, factory.getExtractor("TIDB"));
        assertSame(mysql, factory.getExtractor("OCEANBASE"));
    }

    @Test
    void ddlFactoryReusesOnlyDeclaredFamilyGenerators() {
        DDLGeneratorFactory factory = new DDLGeneratorFactory();
        DDLGenerator postgres = new PostgreSQLDDLGenerator();
        DDLGenerator mysql = new MySQLDDLGenerator();
        ReflectionTestUtils.setField(factory, "generators", Arrays.asList(postgres, mysql));

        factory.init();

        assertSame(postgres, factory.getGenerator("KINGBASE"));
        assertSame(postgres, factory.getGenerator("POLARDB_PG"));
        assertSame(mysql, factory.getGenerator("TIDB"));
        assertSame(mysql, factory.getGenerator("GBASE8A"));
        // OSCAR explicitly has no target DDL generator; it must not silently reuse Oracle rules.
        assertFalse(factory.isSupported("OSCAR"));
    }
}