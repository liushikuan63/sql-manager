package com.sqlmanager.common.dialect;

import com.sqlmanager.common.security.DataSourceInputValidator;
import com.sqlmanager.entity.DataSource;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DBX-06: product catalog separates known products, families and verified input types. */
class DatabaseProductRegistryTest {

    @Test
    void existingSixProductsAreAcceptedWithExpectedFamilies() {
        Set<String> expected = new HashSet<>(Arrays.asList(
                "MYSQL", "ORACLE", "POSTGRESQL", "HIGHGO", "SQLSERVER", "DAMENG"));
        assertTrue(new HashSet<>(DatabaseProductRegistry.acceptedCodes()).containsAll(expected));
        assertEquals(DatabaseDialectFamily.MYSQL, DatabaseProductRegistry.familyOf("MYSQL"));
        assertEquals(DatabaseDialectFamily.POSTGRESQL, DatabaseProductRegistry.familyOf("HIGHGO"));
        assertEquals(DatabaseDialectFamily.ORACLE, DatabaseProductRegistry.familyOf("DAMENG"));
        assertEquals(DatabaseDialectFamily.SQLSERVER, DatabaseProductRegistry.familyOf("SQLSERVER"));
        assertEquals("com.mysql.cj.jdbc.Driver", DatabaseProductRegistry.require("MYSQL").getDriverClass());
    }

    @Test
    void dbxProductsReflectVerifiedAndResearchedLevels() {
        List<String> verifiedL1 = Arrays.asList("KINGBASE", "OPENGAUSS", "POLARDB_PG",
                "OCEANBASE", "TIDB", "GREENPLUM", "HBASE", "INFLUXDB");
        for (String code : verifiedL1) {
            assertTrue(DatabaseProductRegistry.acceptsDataSource(code), code);
            assertEquals(DatabaseProduct.Verification.L1,
                    DatabaseProductRegistry.require(code).getVerification(), code);
        }
        List<String> verifiedL2 = Arrays.asList("MONGODB", "ELASTICSEARCH", "NEO4J");
        for (String code : verifiedL2) {
            assertTrue(DatabaseProductRegistry.acceptsDataSource(code), code);
            assertEquals(DatabaseProduct.Verification.L2,
                    DatabaseProductRegistry.require(code).getVerification(), code);
        }
        List<String> researchedAccepted = Arrays.asList("ANTDB", "GBASE8A", "GBASE8S", "OSCAR");
        for (String code : researchedAccepted) {
            assertTrue(DatabaseProductRegistry.acceptsDataSource(code), code);
            assertEquals(DatabaseProduct.Verification.RESEARCHED,
                    DatabaseProductRegistry.require(code).getVerification(), code);
        }
        assertEquals("com.gbasedbt.jdbc.Driver", DatabaseProductRegistry.require("GBASE8S").getDriverClass());
        assertEquals(9088, DatabaseProductRegistry.require("GBASE8S").getDefaultPort());
        assertEquals(DatabaseDialectFamily.POSTGRESQL, DatabaseProductRegistry.familyOf("KINGBASE"));
        assertEquals(DatabaseDialectFamily.MYSQL, DatabaseProductRegistry.familyOf("OCEANBASE"));
        assertEquals(DatabaseDialectFamily.ORACLE, DatabaseProductRegistry.familyOf("OSCAR"));
    }

    @Test
    void unknownProductIsRejectedAsDataSourceType() {
        assertNull(DatabaseProductRegistry.find("NOT_A_DB"));
        assertThrows(IllegalArgumentException.class, () -> DatabaseProductRegistry.require("NOT_A_DB"));
        DataSource dataSource = new DataSource();
        dataSource.setName("x");
        dataSource.setDbType("NOT_A_DB");
        dataSource.setHost("localhost");
        dataSource.setPort(54321);
        dataSource.setDbName("db");
        dataSource.setUsername("u");
        dataSource.setPassword("p");
        assertThrows(IllegalArgumentException.class, () -> DataSourceInputValidator.validate(dataSource, true));
    }
}
