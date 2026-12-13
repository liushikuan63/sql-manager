package com.sqlmanager.engine.nonrelational;

import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.Value;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Neo4j 非关系型连接器（官方 bolt 驱动，Cypher 语义）。
 *
 * <p>键空间 = database + label；指纹 = 节点数 + 属性键有序哈希前 N；抽样 = 前 K 个节点的属性类型并集。</p>
 */
public class Neo4jConnector extends AbstractNonRelationalConnector {

    @Override
    public String getDbType() {
        return "NEO4J";
    }

    private Driver driver(DataSource ds, String secret) {
        return GraphDatabase.driver("bolt://" + ds.getHost() + ":" + ds.getPort(),
                AuthTokens.basic(ds.getUsername(), secret == null ? "" : secret));
    }

    private String database(DataSource ds, String schema) {
        if (schema != null && !schema.isEmpty()) return schema;
        return ds.getDbName() == null || ds.getDbName().isEmpty() ? "neo4j" : ds.getDbName();
    }

    @Override
    public Map<String, String> testConnection(DataSource ds, String secret) {
        Map<String, String> result = new LinkedHashMap<>();
        Driver driver = driver(ds, secret);
        try {
            Session session = driver.session();
            try {
                result.put("product", "Neo4j");
                Result r = session.run("CALL dbms.components() YIELD versions RETURN versions[0] AS v");
                result.put("version", r.hasNext() ? r.next().get("v").asString() : "unknown");
                result.put("protocol", "bolt");
            } finally {
                session.close();
            }
        } finally {
            driver.close();
        }
        return result;
    }

    @Override
    public List<String> listSchemas(DataSource ds, String secret) {
        List<String> names = new ArrayList<>();
        Driver driver = driver(ds, secret);
        try {
            Session session = driver.session();
            try {
                Result r = session.run("SHOW DATABASES YIELD name RETURN name ORDER BY name");
                while (r.hasNext()) {
                    names.add(r.next().get("name").asString());
                }
            } catch (Exception ignored) {
                names.add(database(ds, null));
            } finally {
                session.close();
            }
        } finally {
            driver.close();
        }
        return names;
    }

    @Override
    public List<Map<String, Object>> listTables(DataSource ds, String secret, String schema) {
        List<Map<String, Object>> tables = new ArrayList<>();
        Driver driver = driver(ds, secret);
        try {
            Session session = driver.session();
            try {
                Result r = session.run("CALL db.labels() YIELD label RETURN label ORDER BY label");
                while (r.hasNext()) {
                    tables.add(table(r.next().get("label").asString(), "label", null));
                }
            } finally {
                session.close();
            }
        } finally {
            driver.close();
        }
        return tables;
    }

    @Override
    public List<Map<String, Object>> listColumns(DataSource ds, String secret, String schema, String table) {
        List<Map<String, Object>> columns = new ArrayList<>();
        Map<String, String> propertyTypes = new LinkedHashMap<>();
        Driver driver = driver(ds, secret);
        try {
            Session session = driver.session();
            try {
                String cypher = "MATCH (n:`" + table + "`) RETURN n LIMIT 100";
                Result r = session.run(cypher);
                while (r.hasNext()) {
                    Record record = r.next();
                    Value node = record.get("n");
                    for (String key : node.keys()) {
                        if (!propertyTypes.containsKey(key)) {
                            propertyTypes.put(key, node.get(key).type().name());
                        }
                    }
                }
            } finally {
                session.close();
            }
        } finally {
            driver.close();
        }
        if (propertyTypes.isEmpty()) {
            propertyTypes.put("id", "STRING");
        }
        for (Map.Entry<String, String> entry : propertyTypes.entrySet()) {
            columns.add(column(entry.getKey(), entry.getValue(), "id".equals(entry.getKey()), true));
        }
        return columns;
    }

    @Override
    public String generateDdl(TableMeta table) {
        String label = table.getTableName();
        String key = "id";
        for (ColumnMeta col : table.getColumns()) {
            if (col.isPrimaryKey()) { key = col.getColumnName(); break; }
        }
        return "CREATE CONSTRAINT `" + label + "_" + key
                + "_unique` IF NOT EXISTS FOR (n:`" + label + "`) REQUIRE n.`"
                + key + "` IS UNIQUE";
    }

    @Override
    public int copyData(DataSource ds, String secret, String schema, String sourceTable, String targetTable) {
        Driver driver = driver(ds, secret);
        try {
            Session session = driver.session();
            try {
                String cypher = "MATCH (s:`" + sourceTable + "`) CREATE (t:`" + targetTable
                        + "`) SET t = properties(s) RETURN count(t) AS copied";
                Result r = session.run(cypher);
                return r.hasNext() ? r.next().get("copied").asInt() : 0;
            } finally {
                session.close();
            }
        } finally {
            driver.close();
        }
    }

    @Override
    public Map<String, String> describeCapabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        caps.put("keySpace", "database + label");
        caps.put("fingerprint", "nodeCount + ordered property-key hash (first N)");
        caps.put("sampling", "first 100 nodes per label, union of property types");
        caps.put("ddl", "CREATE CONSTRAINT / CREATE INDEX");
        caps.put("transaction", "ACID per transaction (graph-native)");
        return caps;
    }

    @Override
    public String getSupportedLevel() {
        return "L2";
    }
}
