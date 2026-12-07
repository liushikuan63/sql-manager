package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Explicit gate against the actual previous package's class bytes, extracted by the acceptance launcher. */
class ManagementSchemaV4BinaryIT {
    @Test void previousBinaryAcceptsFourThenRefusesFiveWithoutTouchingSchemaOrData() throws Exception {
        try (URLClassLoader loader = previousLoader()) {
            Class<?> previous = loader.loadClass("com.sqlmanager.config.ManagementSchemaManager");
            assertNotEquals(ManagementSchemaManager.class, previous);
            JdbcDataSource ds = ManagementSchemaV5Test.versionFour(); JdbcTemplate jdbc = new JdbcTemplate(ds);
            RuntimeExecutionGate gate = mock(RuntimeExecutionGate.class);
            Object old = previous.getConstructor(DataSource.class, RuntimeExecutionGate.class, boolean.class).newInstance(ds, gate, true);
            previous.getMethod("prepareSqlInitialization").invoke(old);
            ManagementSchemaManager upgrade = ManagementSchemaV5Test.manager(ds, true);
            upgrade.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds); upgrade.validateAndRecord();
            jdbc.execute("ALTER TABLE t_migration_task DROP COLUMN time_end");
            Object before = jdbc.queryForList("SELECT * FROM t_management_schema_version");
            InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                    () -> previous.getMethod("prepareSqlInitialization").invoke(old));
            assertTrue(failure.getCause() instanceof IllegalStateException);
            assertEquals(before, jdbc.queryForList("SELECT * FROM t_management_schema_version"));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='T_MIGRATION_TASK' AND column_name='TIME_END'", Integer.class));
        }
    }

    static URLClassLoader previousLoader() throws Exception {
        String directory = System.getProperty("etl.previous.schema.classes");
        assertNotNull(directory, "Supply class bytes extracted from the frozen v4 backend package");
        return new URLClassLoader(new URL[]{Paths.get(directory).toUri().toURL()}, ManagementSchemaV4BinaryIT.class.getClassLoader()) {
            @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals("com.sqlmanager.config.ManagementSchemaManager") || name.startsWith("com.sqlmanager.config.ManagementSchemaManager$")
                        || name.equals("com.sqlmanager.config.DataInitializer") || name.startsWith("com.sqlmanager.config.DataInitializer$")) {
                    Class<?> found = findLoadedClass(name); if (found == null) found = findClass(name);
                    if (resolve) resolveClass(found); return found;
                }
                return super.loadClass(name, resolve);
            }
        };
    }
}
