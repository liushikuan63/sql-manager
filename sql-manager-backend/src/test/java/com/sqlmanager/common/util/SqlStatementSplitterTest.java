package com.sqlmanager.common.util;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlStatementSplitterTest {

    @Test
    void preservesSemicolonsInsideLiteralsQuotedIdentifiersAndComments() {
        String script = "CREATE TABLE `a;b` (`value` VARCHAR(20) DEFAULT 'x;y');\n"
                + "COMMENT ON TABLE \"a;b\" IS 'owner; note';\n"
                + "-- a comment; that remains part of the statement\n"
                + "CREATE INDEX [ix;name] ON [a;b] ([value]);";

        assertEquals(Arrays.asList(
                "CREATE TABLE `a;b` (`value` VARCHAR(20) DEFAULT 'x;y')",
                "COMMENT ON TABLE \"a;b\" IS 'owner; note'",
                "-- a comment; that remains part of the statement\nCREATE INDEX [ix;name] ON [a;b] ([value])"),
                SqlStatementSplitter.split(script));
    }
}
