package com.sqlmanager.engine.nonrelational;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.sqlmanager.engine.metadata.model.ColumnMeta;
import com.sqlmanager.engine.metadata.model.TableMeta;
import com.sqlmanager.entity.DataSource;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MongoDB 非关系型连接器（官方 sync 驱动，文档协议）。
 *
 * <p>键空间 = 数据库 + 集合；指纹 = 集合文档数 + _id 有序哈希前 N；抽样 = 前 K 条文档的字段并集。</p>
 */
public class MongoConnector extends AbstractNonRelationalConnector {

    @Override
    public String getDbType() {
        return "MONGODB";
    }

    private String connectionString(DataSource ds, String secret) {
        StringBuilder sb = new StringBuilder("mongodb://");
        if (ds.getUsername() != null && !ds.getUsername().isEmpty()) {
            sb.append(ds.getUsername()).append(':').append(secret == null ? "" : secret).append('@');
        }
        sb.append(ds.getHost()).append(':').append(ds.getPort()).append('/');
        if (ds.getDbName() != null && !ds.getDbName().isEmpty()) {
            sb.append("?authSource=admin");
        }
        return sb.toString();
    }

    private MongoClient client(DataSource ds, String secret) {
        return MongoClients.create(connectionString(ds, secret));
    }

    @Override
    public Map<String, String> testConnection(DataSource ds, String secret) {
        try (MongoClient client = client(ds, secret)) {
            Document buildInfo = client.getDatabase("admin").runCommand(new Document("buildInfo", 1));
            Map<String, String> result = new LinkedHashMap<>();
            result.put("product", "MongoDB");
            result.put("version", String.valueOf(buildInfo.getString("version")));
            result.put("protocol", "mongodb");
            return result;
        }
    }

    @Override
    public List<String> listSchemas(DataSource ds, String secret) {
        List<String> names = new ArrayList<>();
        try (MongoClient client = client(ds, secret)) {
            for (String name : client.listDatabaseNames()) {
                names.add(name);
            }
        }
        return names;
    }

    @Override
    public List<Map<String, Object>> listTables(DataSource ds, String secret, String schema) {
        List<Map<String, Object>> tables = new ArrayList<>();
        try (MongoClient client = client(ds, secret)) {
            MongoDatabase db = client.getDatabase(resolveSchema(ds, schema));
            for (String name : db.listCollectionNames()) {
                tables.add(table(name, "collection", null));
            }
        }
        return tables;
    }

    @Override
    public List<Map<String, Object>> listColumns(DataSource ds, String secret, String schema, String table) {
        List<Map<String, Object>> columns = new ArrayList<>();
        Map<String, String> fieldTypes = new LinkedHashMap<>();
        try (MongoClient client = client(ds, secret)) {
            MongoDatabase db = client.getDatabase(resolveSchema(ds, schema));
            MongoCollection<Document> collection = db.getCollection(table);
            // 抽样前 100 条文档，合并字段并推断 BSON 类型；_id 视为事实主键。
            FindIterable<Document> docs = collection.find().limit(100);
            try (MongoCursor<Document> cursor = docs.iterator()) {
                while (cursor.hasNext()) {
                    Document doc = cursor.next();
                    for (Map.Entry<String, Object> entry : doc.entrySet()) {
                        String inferred = inferType(entry.getValue());
                        String previous = fieldTypes.get(entry.getKey());
                        if (previous == null || "null".equals(previous)) {
                            fieldTypes.put(entry.getKey(), inferred);
                        }
                    }
                }
            }
            if (fieldTypes.isEmpty()) {
                fieldTypes.put("_id", "ObjectId");
            }
        }
        for (Map.Entry<String, String> entry : fieldTypes.entrySet()) {
            columns.add(column(entry.getKey(), entry.getValue(), "_id".equals(entry.getKey()), true));
        }
        return columns;
    }

    private String resolveSchema(DataSource ds, String schema) {
        if (schema != null && !schema.isEmpty()) {
            return schema;
        }
        return ds.getDbName() == null || ds.getDbName().isEmpty() ? "test" : ds.getDbName();
    }

    private String inferType(Object value) {
        if (value == null) return "null";
        if (value instanceof ObjectId) return "ObjectId";
        if (value instanceof String) return "String";
        if (value instanceof Integer) return "Int32";
        if (value instanceof Long) return "Int64";
        if (value instanceof Double) return "Double";
        if (value instanceof Boolean) return "Boolean";
        if (value instanceof java.util.Date) return "Date";
        if (value instanceof List) return "Array";
        if (value instanceof Document) return "Object";
        return value.getClass().getSimpleName();
    }

    @Override
    public String generateDdl(TableMeta table) {
        StringBuilder ddl = new StringBuilder();
        ddl.append("db.createCollection(\"").append(table.getTableName()).append("\")");
        if (table.getIndexes() != null) {
            for (com.sqlmanager.engine.metadata.model.IndexMeta index : table.getIndexes()) {
                ddl.append(";\ndb.").append(table.getTableName()).append(".createIndex(");
                StringBuilder keys = new StringBuilder("{");
                List<String> cols = index.getColumnNames();
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) keys.append(", ");
                    keys.append('"').append(cols.get(i)).append("\": 1");
                }
                keys.append('}');
                ddl.append(keys);
                ddl.append(index.isUnique() ? ", {unique: true}" : "");
                ddl.append(")");
            }
        }
        return ddl.toString();
    }

    @Override
    public int copyData(DataSource ds, String secret, String schema, String sourceTable, String targetTable) {
        int copied = 0;
        try (MongoClient client = client(ds, secret)) {
            MongoDatabase db = client.getDatabase(resolveSchema(ds, schema));
            MongoCollection<Document> source = db.getCollection(sourceTable);
            MongoCollection<Document> target = db.getCollection(targetTable);
            target.drop();
            List<Document> batch = new ArrayList<>();
            try (MongoCursor<Document> cursor = source.find().iterator()) {
                while (cursor.hasNext()) {
                    Document doc = cursor.next();
                    Document copy = new Document(doc);
                    copy.remove("_id");
                    batch.add(copy);
                    if (batch.size() >= 500) {
                        target.insertMany(batch);
                        copied += batch.size();
                        batch.clear();
                    }
                }
            }
            if (!batch.isEmpty()) {
                target.insertMany(batch);
                copied += batch.size();
            }
        }
        return copied;
    }

    @Override
    public Map<String, String> describeCapabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        caps.put("keySpace", "database + collection");
        caps.put("fingerprint", "documentCount + ordered _id hash (first N)");
        caps.put("sampling", "first 100 documents, union of BSON field types");
        caps.put("ddl", "db.createCollection + createIndex");
        caps.put("transaction", "single-document atomic; multi-document requires replica set");
        return caps;
    }

    @Override
    public String getSupportedLevel() {
        return "L2";
    }
}
