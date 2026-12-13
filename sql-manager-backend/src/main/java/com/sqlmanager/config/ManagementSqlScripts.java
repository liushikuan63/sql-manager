package com.sqlmanager.config;

import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * Executes the management SQL resources in an explicitly ordered phase. Resource resolution mirrors
 * Spring Boot's initializer (pattern resolver, optional prefix, readable-only resources), but the
 * order is owned here so a legacy to v7 upgrade can run its preflight before any DDL.
 */
final class ManagementSqlScripts {
    private final DataSource dataSource;
    private final ResourceLoader resourceLoader;
    private final boolean continueOnError;
    private final String separator;
    private final Charset encoding;

    ManagementSqlScripts(DataSource dataSource, ResourceLoader resourceLoader,
                         boolean continueOnError, String separator, Charset encoding) {
        this.dataSource = dataSource;
        this.resourceLoader = resourceLoader;
        this.continueOnError = continueOnError;
        this.separator = separator == null ? ";" : separator;
        this.encoding = encoding;
    }

    /** Runs the given locations in order and returns whether at least one script executed. */
    boolean run(List<String> locations) {
        List<Resource> scripts = resolve(locations);
        if (scripts.isEmpty()) return false;
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.setContinueOnError(continueOnError);
        populator.setSeparator(separator);
        if (encoding != null) populator.setSqlScriptEncoding(encoding.name());
        for (Resource script : scripts) populator.addScript(script);
        DatabasePopulatorUtils.execute(populator, dataSource);
        return true;
    }

    List<Resource> resolve(List<String> locations) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(resourceLoader);
        List<Resource> result = new ArrayList<>();
        for (String location : locations) {
            boolean optional = location.startsWith("optional:");
            String path = optional ? location.substring("optional:".length()) : location;
            try {
                Resource[] found = resolver.getResources(path);
                if (found.length == 0 && !optional) {
                    throw new IllegalStateException("No SQL scripts found at location '" + path + "'");
                }
                for (Resource resource : found) {
                    if (resource.isReadable()) result.add(resource);
                }
            } catch (Exception failure) {
                if (!optional) {
                    throw new IllegalStateException("Unable to resolve SQL scripts at location '" + path + "'", failure);
                }
            }
        }
        return result;
    }
}
