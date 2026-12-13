package com.sqlmanager.engine.metadata;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DBX-05 regression guard for the TDengine catalog queries.
 *
 * <p>Measured on TDengine 3.3.0.0: {@code information_schema.ins_tables} exposes
 * {@code type} (values {@code NORMAL_TABLE} / {@code CHILD_TABLE}) and has no {@code table_type}
 * column. Selecting an unknown column makes the server reject the whole statement, and the
 * extractor used to swallow that {@code SQLException} into an empty table list — so a probe
 * reported {@code DBX_TABLES_OK count=0} while the database did contain tables. These tests fail
 * if a column name that the server does not expose comes back into any query.</p>
 */
class TDengineCatalogQueryTest {

    private static final Pattern SELECT_LIST =
            Pattern.compile("(?is)^\\s*select\\s+(.*?)\\s+from\\s+");

    @Test
    void tableListQueryOnlySelectsColumnsTheServerActuallyExposes() {
        assertQueryUsesOnlyKnownColumns(TDengineMetadataExtractor.TABLE_LIST_SQL,
                TDengineMetadataExtractor.INS_TABLES_COLUMNS);
    }

    @Test
    void tableCommentQueryOnlySelectsColumnsTheServerActuallyExposes() {
        assertQueryUsesOnlyKnownColumns(TDengineMetadataExtractor.TABLE_COMMENT_SQL,
                TDengineMetadataExtractor.INS_TABLES_COLUMNS);
    }

    /**
     * The negative control: {@code table_type} is the name that used to be here and the server
     * rejects it. If the allowlist ever "learns" this name, the guard above becomes useless.
     */
    @Test
    void theRejectedColumnNameIsNotInTheAllowlist() {
        assertFalse(TDengineMetadataExtractor.INS_TABLES_COLUMNS.contains("table_type"),
                "ins_tables has no table_type column; the server answers "
                        + "'Invalid column name: table_type'");
        assertTrue(TDengineMetadataExtractor.INS_TABLES_COLUMNS.contains("type"));
        assertTrue(TDengineMetadataExtractor.INS_TABLES_COLUMNS.contains("table_comment"));
    }

    @Test
    void theTableListQueryFiltersByDatabaseSoOneInstanceCannotLeakAnotherDatabasesTables() {
        String sql = TDengineMetadataExtractor.TABLE_LIST_SQL.toLowerCase(Locale.ROOT);
        assertTrue(sql.contains("where db_name = ?"), sql);
        // The allowlist check above is meaningless if the query stops targeting ins_tables.
        assertTrue(sql.contains("information_schema.ins_tables"), sql);
        // Child tables of a supertable are filtered by the extractor, so the type column must be
        // selected; without it the extractor cannot tell a normal table from a partition.
        assertTrue(sql.contains("type"), sql);
    }

    @Test
    void columnListQueryTargetsInsColumnsForTheRequestedTable() {
        String sql = TDengineMetadataExtractor.COLUMN_LIST_SQL.toLowerCase(Locale.ROOT);
        assertTrue(sql.contains("information_schema.ins_columns"), sql);
        assertTrue(sql.contains("where db_name = ? and table_name = ?"), sql);
        assertTrue(sql.contains("col_name"), sql);
        assertTrue(sql.contains("col_type"), sql);
    }

    private static void assertQueryUsesOnlyKnownColumns(String sql, java.util.Set<String> allowed) {
        Matcher matcher = SELECT_LIST.matcher(sql);
        assertTrue(matcher.find(), "cannot locate the select list in: " + sql);
        List<String> selected = new ArrayList<>();
        for (String raw : matcher.group(1).split(",")) {
            String name = raw.trim();
            if (name.isEmpty()) continue;
            // Aliases are not used in these queries; keep the raw token so an alias would fail.
            selected.add(name.toLowerCase(Locale.ROOT));
        }
        assertFalse(selected.isEmpty(), "no selected columns parsed from: " + sql);
        for (String column : selected) {
            assertTrue(allowed.contains(column),
                    "query selects '" + column + "' which information_schema.ins_tables does not "
                            + "expose; allowed: " + allowed + "; query: " + sql);
        }
        assertEquals(selected.size(), selected.stream().distinct().count(),
                "duplicate selected column in: " + sql);
    }
}
