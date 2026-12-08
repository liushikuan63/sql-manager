package com.sqlmanager.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** The actual frozen v5 package's manager/initializer bytes, not a rebuilt previous-source fixture. */
class ManagementSchemaV5BinaryIT {
    @Test void exactPreviousBinaryAcceptsFiveAndRefusesSixWithoutChangingSchemaOrHistory() throws Exception {
        JdbcDataSource ds = ManagementSchemaV5Test.database(); script(ds,"h2"); JdbcTemplate jdbc = new JdbcTemplate(ds);
        try (URLClassLoader loader = previousLoader()) {
            Class<?> previous = previousClass(loader);
            Object old = previous.getConstructor(DataSource.class,RuntimeExecutionGate.class,boolean.class)
                    .newInstance(ds,mock(RuntimeExecutionGate.class),true);
            previous.getMethod("prepareSqlInitialization").invoke(old); previous.getMethod("validateAndRecord").invoke(old);
            assertEquals(5,ManagementSchemaV6Test.version(jdbc)); assertFalse(ManagementSchemaV6Test.table(jdbc));
            jdbc.update("INSERT INTO t_etl_run_result VALUES('historical',7,?,'{ \"readRows\" : 0 }',CURRENT_TIMESTAMP)",ManagementSchemaV6Test.hash());
            jdbc.update("INSERT INTO t_etl_run_diagnostics VALUES('historical',7,?,'{ \"version\" : 1 }',CURRENT_TIMESTAMP)",ManagementSchemaV6Test.hash());
            Object summary = jdbc.queryForList("SELECT * FROM t_etl_run_result");
            Object diagnostics = jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics");
            ManagementSchemaManager upgrade = ManagementSchemaV5Test.manager(ds,true);
            upgrade.prepareSqlInitialization(); ManagementSchemaV5Test.script(ds); upgrade.validateAndRecord();
            Object ledger = jdbc.queryForList("SELECT * FROM t_management_schema_version");
            Object columns = jdbc.queryForList("SELECT table_name,column_name,data_type,is_nullable FROM information_schema.columns WHERE table_schema='PUBLIC' ORDER BY table_name,ordinal_position");
            InvocationTargetException refusal = assertThrows(InvocationTargetException.class,
                    () -> previous.getMethod("prepareSqlInitialization").invoke(old));
            assertTrue(refusal.getCause() instanceof IllegalStateException);
            assertEquals(6,ManagementSchemaV6Test.version(jdbc)); assertEquals(ledger,jdbc.queryForList("SELECT * FROM t_management_schema_version"));
            assertEquals(columns,jdbc.queryForList("SELECT table_name,column_name,data_type,is_nullable FROM information_schema.columns WHERE table_schema='PUBLIC' ORDER BY table_name,ordinal_position"));
            assertEquals(summary,jdbc.queryForList("SELECT * FROM t_etl_run_result"));
            assertEquals(diagnostics,jdbc.queryForList("SELECT * FROM t_etl_run_diagnostics"));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM t_etl_run_reject",Integer.class));
        }
    }

    static Class<?> previousClass(URLClassLoader loader) throws Exception {
        Class<?> previous = loader.loadClass("com.sqlmanager.config.ManagementSchemaManager");
        assertNotEquals(ManagementSchemaManager.class,previous);
        Field version = previous.getDeclaredField("CURRENT_VERSION"); version.setAccessible(true);
        assertEquals(5,version.getInt(null),"The acceptance package must really contain schema5 classes");
        assertSame(loader,loader.loadClass("com.sqlmanager.config.DataInitializer").getClassLoader());
        return previous;
    }

    static URLClassLoader previousLoader() throws Exception {
        String directory = System.getProperty("etl.previous.v5.classes");
        URL root = directory == null ? oldJarRoot() : Paths.get(directory).toUri().toURL();
        return new URLClassLoader(new URL[]{root},ManagementSchemaV5BinaryIT.class.getClassLoader()) {
            @Override protected synchronized Class<?> loadClass(String name,boolean resolve) throws ClassNotFoundException {
                if (name.equals("com.sqlmanager.config.ManagementSchemaManager") || name.startsWith("com.sqlmanager.config.ManagementSchemaManager$")
                        || name.equals("com.sqlmanager.config.DataInitializer") || name.startsWith("com.sqlmanager.config.DataInitializer$")) {
                    Class<?> found = findLoadedClass(name); if (found == null) found = findClass(name);
                    if (resolve) resolveClass(found); return found;
                }
                return super.loadClass(name,resolve);
            }
        };
    }

    static void script(DataSource ds,String engine) throws Exception {
        String scripts = System.getProperty("etl.previous.v5.scripts");
        Resource resource = scripts == null ? new UrlResource(new URL(oldJarRoot(),"sql/schema-" + engine + ".sql"))
                : new FileSystemResource(Paths.get(scripts,"schema-" + engine + ".sql").toFile());
        new ResourceDatabasePopulator(resource).execute(ds);
    }

    private static URL oldJarRoot() throws Exception {
        String jar = System.getProperty("etl.reject.old.v5.jar");
        assertNotNull(jar,"Supply the frozen v5 package, or launcher-extracted v5 classes/scripts");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Paths.get(jar)));
        StringBuilder hex = new StringBuilder(); for (byte value : digest) hex.append(String.format("%02x",value & 255));
        assertEquals("e1552ab94519bfed608df7c0a63961368d1a7eaaae3dec43e4ccb574f337c5bd",hex.toString());
        return new URL("jar:" + Paths.get(jar).toUri().toURL() + "!/BOOT-INF/classes/");
    }
}
