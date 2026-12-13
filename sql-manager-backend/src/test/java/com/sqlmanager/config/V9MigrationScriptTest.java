package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the SHIPPED v9 script, not a hand-written copy, so drift between the migration files
 * and the contract is caught by the build.
 */
class V9MigrationScriptTest {

    private static final List<String> V9_TABLES = Arrays.asList(
            "t_etl_asset", "t_etl_asset_version", "t_etl_consumer_revision", "t_etl_consumer_head",
            "t_etl_asset_ref", "t_etl_asset_share_event", "t_etl_asset_share_head",
            "t_etl_flow_lifecycle_head");

    private static JdbcTemplate install() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:v9-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/schema-h2.sql"),
                new ClassPathResource("sql/migration/v8-h2.sql"),
                new ClassPathResource("sql/migration/v9-h2.sql")).execute(dataSource);
        return new JdbcTemplate(dataSource);
    }

    @Test
    void shippedV9ScriptCreatesEveryContractTable() {
        JdbcTemplate jdbc = install();
        for (String table : V9_TABLES) {
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name)=UPPER(?)",
                    Integer.class, table).intValue(), "v9 script must create " + table);
        }
    }

    @Test
    void rerunIsIdempotent() {
        JdbcTemplate jdbc = install();
        // Re-applying the shipped script must not fail (CREATE IF NOT EXISTS everywhere).
        new ResourceDatabasePopulator(
                new ClassPathResource("sql/migration/v9-h2.sql")).execute(jdbc.getDataSource());
        assertEquals(V9_TABLES.size(), jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name) IN ("
                        + "'T_ETL_ASSET','T_ETL_ASSET_VERSION','T_ETL_CONSUMER_REVISION','T_ETL_CONSUMER_HEAD',"
                        + "'T_ETL_ASSET_REF','T_ETL_ASSET_SHARE_EVENT','T_ETL_ASSET_SHARE_HEAD',"
                        + "'T_ETL_FLOW_LIFECYCLE_HEAD')", Integer.class).intValue());
    }

    @Test
    void assetRefIsTheOnlyResolvedRefStore() {
        JdbcTemplate jdbc = install();
        // The contract forbids a second resolved-ref array inside the revision definition.
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE UPPER(table_name)='T_ETL_CONSUMER_REVISION'"
                        + " AND LOWER(column_name) LIKE '%ref%'", Integer.class).intValue(),
                "consumer revision must not embed resolved refs");
        // The ref table must carry an index whose FIRST column is asset_id, so the
        // asset -> consumers lookup never degrades into a table scan. Counting rows that
        // merely mention asset_id is wrong: the primary key (consumer_revision_id first) and
        // the FK index also mention it. Assert the leading-column property instead.
        Integer leadingIndexes = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT index_name) FROM information_schema.index_columns"
                        + " WHERE UPPER(table_name)='T_ETL_ASSET_REF' AND ordinal_position=1"
                        + " AND LOWER(column_name)='asset_id'", Integer.class);
        assertTrue(leadingIndexes != null && leadingIndexes >= 1,
                "an index must lead with asset_id for fanout/archive checks, got " + leadingIndexes);
    }

    @Test
    void consumerHeadIsKeyedByFlowVersionNotAsset() {
        JdbcTemplate jdbc = install();
        Integer assetOwner = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE UPPER(table_name)='T_ETL_CONSUMER_HEAD' AND LOWER(column_name)='asset_id'",
                Integer.class);
        assertEquals(0, assetOwner.intValue(), "asset ownership is out of scope for consumer heads");
        assertTrue(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE UPPER(table_name)='T_ETL_CONSUMER_HEAD' AND LOWER(column_name)='flow_version_no'",
                Integer.class) == 1);
    }

    @Test
    void lifecycleHeadIsSeparateFromOwnershipMapping() {
        JdbcTemplate jdbc = install();
        // v8's ownership table must not carry lifecycle state.
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE UPPER(table_name)='T_ETL_FLOW_PROJECT'"
                        + " AND LOWER(column_name) LIKE '%lifecycle%'", Integer.class).intValue(),
                "ownership mapping must not duplicate lifecycle truth");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE UPPER(table_name)='T_ETL_FLOW_LIFECYCLE_HEAD'"
                        + " AND LOWER(column_name)='lifecycle_state'", Integer.class).intValue());
    }
}
