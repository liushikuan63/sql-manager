package com.sqlmanager.engine.migration;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataConverterTemporalTest {

    private final DataConverter converter = new DataConverter();

    @Test
    void mysqlTimestampRowPreservesInstantAndUsesUtcCalendarForPlainTargetsInAnyJvmZone() {
        java.util.TimeZone original = java.util.TimeZone.getDefault();
        OffsetDateTime instant = OffsetDateTime.parse("2026-11-07T20:30:00.123456+08:00");
        try {
            for (String zone : new String[]{"UTC", "Asia/Shanghai"}) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone));
                MigrationContext context = MigrationContext.builder().srcDbType("MYSQL")
                        .destDbType("POSTGRESQL").columnMappings(java.util.Collections.singletonList(
                                MigrationContext.ColumnMapping.builder().srcTypeName("TIMESTAMP(6)")
                                        .srcJdbcType(Types.TIMESTAMP).destTypeName("TIMESTAMP(6)")
                                        .destJdbcType(Types.TIMESTAMP).build())).build();
                Timestamp converted = (Timestamp) converter.convertRow(new Object[]{instant}, context)[0];
                assertEquals(LocalDateTime.parse("2026-11-07T12:30:00.123456"), converted.toLocalDateTime());
                context.setDestDbType("MYSQL");
                assertSame(instant, converter.convertRow(new Object[]{instant}, context)[0]);
            }
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void convertsLocalDateTimeWithoutLosingCalendarOrFractionalFields() {
        LocalDateTime[] sources = {
                LocalDateTime.parse("2026-01-02T00:00:00"),
                LocalDateTime.parse("2024-02-29T23:59:59.123456789")
        };
        for (LocalDateTime source : sources) {
            for (String target : new String[]{"TIMESTAMP", "TIMESTAMP(9)", "DATETIME(6)"}) {
                Timestamp converted = (Timestamp) converter.convert(source, Types.TIMESTAMP,
                        target, Types.TIMESTAMP);

                assertEquals(source, converted.toLocalDateTime());
                assertEquals(source.getNano(), converted.getNanos());
            }
        }
    }

    @Test
    void rejectsLocalTimeAsTimestampWithoutAnExplicitCalendarDate() {
        assertThrows(IllegalArgumentException.class,
                () -> converter.convert(LocalTime.of(12, 30), Types.TIME,
                        "TIMESTAMP", Types.TIMESTAMP));
    }

    @Test
    void preservesStandardOffsetDateTimeForZoneAwareTargetsAndIsoTextFallback() {
        OffsetDateTime source = OffsetDateTime.parse("2024-01-02T03:04:05.123456789+05:30");

        assertSame(source, converter.convert(source, Types.TIMESTAMP_WITH_TIMEZONE,
                "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE));
        assertSame(source, converter.convert(source, Types.TIMESTAMP_WITH_TIMEZONE,
                "DATETIMEOFFSET", Types.TIMESTAMP_WITH_TIMEZONE));
        assertEquals(source.toString(), converter.convert(source, Types.TIMESTAMP_WITH_TIMEZONE,
                "VARCHAR(35)", Types.VARCHAR));
        assertEquals(Timestamp.valueOf(source.toLocalDateTime()),
                converter.convert(source, Types.TIMESTAMP_WITH_TIMEZONE,
                        "DATETIME(6)", Types.TIMESTAMP));
    }

    @Test
    void convertsSqlServerDateTimeOffsetWithoutACompileTimeDriverReference() throws Exception {
        Class<?> vendorClass = Class.forName("microsoft.sql.DateTimeOffset");
        Method factory = vendorClass.getMethod("valueOf", Timestamp.class, int.class);
        Object vendorValue = factory.invoke(null,
                Timestamp.valueOf("2024-01-02 03:04:05.123456789"), 330);
        OffsetDateTime expected = (OffsetDateTime) vendorClass
                .getMethod("getOffsetDateTime").invoke(vendorValue);

        Object converted = converter.convert(vendorValue, Types.TIMESTAMP_WITH_TIMEZONE,
                "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE);

        assertEquals(expected, converted);
    }

    @Test
    void convertsAnUnknownVendorObjectThroughAStandardOffsetAccessor() {
        OffsetDateTime expected = OffsetDateTime.parse("2024-03-04T05:06:07-03:30");

        Object converted = converter.convert(new SyntheticTimestampWithZone(expected),
                Types.TIMESTAMP_WITH_TIMEZONE,
                "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE);

        assertEquals(expected, converted);
    }

    @Test
    void convertsVendorAccessorReturningZonedDateTime() {
        ZonedDateTime expected = ZonedDateTime.parse("2024-03-04T05:06:07+05:30[Asia/Colombo]");

        Object converted = converter.convert(new SyntheticZonedTimestamp(expected),
                Types.TIMESTAMP_WITH_TIMEZONE,
                "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE);

        assertEquals(expected.toOffsetDateTime(), converted);
    }

    @Test
    void convertsSyntheticOracleTimestampTzWithNumericOffset() throws Exception {
        Object vendorValue = newOracleTemporal("oracle.sql.TIMESTAMPTZ", new byte[]{
                120, 124, 1, 2, 4, 5, 6, 0, 0, 0, 0, 25, 90
        });

        Object converted = converter.convert(vendorValue, Types.TIMESTAMP_WITH_TIMEZONE,
                "TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE);

        assertEquals(OffsetDateTime.parse("2024-01-02T08:34:05+05:30"), converted);
    }

    @Test
    void rejectsOracleTimestampLtzWhenItsSessionZoneCannotBeRecovered() throws Exception {
        Object vendorValue = newOracleTemporal("oracle.sql.TIMESTAMPLTZ", new byte[]{
                120, 124, 1, 2, 4, 5, 6
        });

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> converter.convert(vendorValue, Types.TIMESTAMP_WITH_TIMEZONE,
                        "TIMESTAMP", Types.TIMESTAMP));

        assertTrue(error.getMessage().contains("oracle.sql.TIMESTAMPLTZ"));
    }

    private Object newOracleTemporal(String className, byte[] bytes) throws Exception {
        Class<?> vendorClass = Class.forName(className);
        Constructor<?> constructor = vendorClass.getConstructor(byte[].class);
        return constructor.newInstance((Object) bytes);
    }

    static final class SyntheticTimestampWithZone {
        private final OffsetDateTime value;

        SyntheticTimestampWithZone(OffsetDateTime value) {
            this.value = value;
        }

        public OffsetDateTime getOffsetDateTime() {
            return value;
        }
    }

    static final class SyntheticZonedTimestamp {
        private final ZonedDateTime value;

        SyntheticZonedTimestamp(ZonedDateTime value) {
            this.value = value;
        }

        public ZonedDateTime getOffsetDateTime() {
            return value;
        }
    }
}
