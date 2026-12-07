package com.sqlmanager.engine.metadata;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLDataException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MySQL 的 LONGTEXT/LONGBLOB 在 INFORMATION_SCHEMA 中 CHARACTER_MAXIMUM_LENGTH 为
 * 4294967295（超出 int 范围）。若直接 getInt，驱动抛 SQLDataException 并让整张表的
 * 列采集失败，导致包含一个大文本列的表全部列丢失。
 */
class MySQLMetadataExtractorOverflowTest {

    private final MySQLMetadataExtractor extractor = new MySQLMetadataExtractor();

    @Test
    void longTextLengthBeyondIntegerRangeDoesNotAbortColumnExtraction() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement pkStatement = mock(PreparedStatement.class);
        PreparedStatement columnStatement = mock(PreparedStatement.class);
        ResultSet pkRows = mock(ResultSet.class);
        ResultSet columnRows = mock(ResultSet.class);

        when(connection.prepareStatement(anyString()))
                .thenReturn(pkStatement, columnStatement);
        when(pkStatement.executeQuery()).thenReturn(pkRows);
        when(pkRows.next()).thenReturn(false);
        when(columnStatement.executeQuery()).thenReturn(columnRows);
        when(columnRows.next()).thenReturn(true, true, false);

        // 第 1 行：普通 int 主键；第 2 行：longtext，长度值超出 int 范围。
        // 精确复现 Connector/J 行为：getInt 抛 SQLDataException，getLong 正常返回值
        when(columnRows.getString("COLUMN_NAME")).thenReturn("id", "payload");
        when(columnRows.getString("DATA_TYPE")).thenReturn("INT", "LONGTEXT");
        when(columnRows.getString("COLUMN_TYPE")).thenReturn("int", "longtext");
        when(columnRows.getString("EXTRA")).thenReturn(null);
        when(columnRows.getString("IS_NULLABLE")).thenReturn("NO");
        when(columnRows.getInt("ORDINAL_POSITION")).thenReturn(1, 2);
        when(columnRows.getLong("CHARACTER_MAXIMUM_LENGTH"))
                .thenReturn(0L, 4294967295L);
        when(columnRows.getInt("CHARACTER_MAXIMUM_LENGTH"))
                .thenReturn(0)
                .thenThrow(new SQLDataException(
                        "Value '4294967295' is outside of valid range for type java.lang.Integer"));

        List<ColumnMeta> columns = extractor.extractColumns(connection, "sql_manager", "dm_probe_src");

        assertEquals(2, columns.size(), "大文本列不应中断整张表的列采集");
        assertEquals("id", columns.get(0).getColumnName());
        assertEquals("payload", columns.get(1).getColumnName());
        // 保留“非常大”的语义而不是返回 null：null 会让带占位符的规则退化成无长度的
        // VARCHAR，从而生成非法 DDL；钳制后的数值仍会被方言边界校验拒绝，属于失败关闭
        assertEquals(Integer.valueOf(Integer.MAX_VALUE), columns.get(1).getCharMaxLength());
    }
}
