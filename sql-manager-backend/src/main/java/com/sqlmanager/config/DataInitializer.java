package com.sqlmanager.config;

import com.sqlmanager.entity.MigrationConfig;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.MigrationConfigMapper;
import com.sqlmanager.mapper.SysUserMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import cn.hutool.crypto.digest.BCrypt;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 应用启动后自动初始化数据
 * - 按显式开关执行兼容性 schema 升级
 * - 按显式开关创建一次性的初始管理员账号
 */
@Slf4j
@Component
public class DataInitializer implements CommandLineRunner {

    static final int INITIAL_ADMIN_MAX_USERNAME_LENGTH = 64;
    static final int INITIAL_ADMIN_MAX_REAL_NAME_LENGTH = 64;
    static final int INITIAL_ADMIN_MIN_PASSWORD_LENGTH = 12;
    static final int INITIAL_ADMIN_MAX_PASSWORD_UTF8_BYTES = 72;

    @Autowired
    private SysUserMapper userMapper;

    @Autowired
    private MigrationConfigMapper configMapper;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ManagementDatabasePlatform managementDatabasePlatform;

    @Value("${app.schema-migration.enabled:false}")
    private boolean schemaMigrationEnabled;

    @Value("${app.bootstrap.enabled:false}")
    private boolean bootstrapEnabled;

    @Value("${app.bootstrap.admin-username:}")
    private String initialAdminUsername;

    @Value("${app.bootstrap.admin-password:}")
    private String initialAdminPassword;

    @Value("${app.bootstrap.admin-real-name:系统管理员}")
    private String initialAdminRealName;

    @Override
    public void run(String... args) {
        if (schemaMigrationEnabled) {
            migrateDatabase();
        } else {
            log.info("已跳过自动 schema 升级；如需执行兼容性升级，请显式设置 APP_SCHEMA_MIGRATION_ENABLED=true");
        }

        bootstrapAdministrator();

        // 打印配置数量
        Long configCount = configMapper.selectCount(null);
        log.info("系统配置项数量: {}", configCount);
    }

    /**
     * Creates an administrator once. Existing users are deliberately never reset,
     * including when this flag remains enabled after the first deployment.
     */
    private void bootstrapAdministrator() {
        if (!bootstrapEnabled) {
            return;
        }
        validateBootstrapInput(initialAdminUsername, initialAdminPassword, initialAdminRealName);
        String username = initialAdminUsername.trim();
        SysUser existing = userMapper.selectOne(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        if (existing != null) {
            log.info("初始管理员 [{}] 已存在，保留现有密码与角色", username);
            return;
        }

        SysUser administrator = new SysUser();
        administrator.setUsername(username);
        administrator.setPassword(BCrypt.hashpw(initialAdminPassword, BCrypt.gensalt()));
        administrator.setRealName(initialAdminRealName);
        administrator.setRole("ADMIN");
        administrator.setStatus(1);
        try {
            userMapper.insert(administrator);
            log.info("已创建一次性初始管理员 [{}]；请在完成部署后关闭 APP_BOOTSTRAP_ENABLED", username);
        } catch (DuplicateKeyException e) {
            // A second node can create the same bootstrap account after this node's lookup.
            SysUser concurrentAdministrator = userMapper.selectOne(
                    new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
            if (concurrentAdministrator != null) {
                log.info("初始管理员 [{}] 已由并发实例创建，保留现有密码与角色", username);
                return;
            }
            throw e;
        }
    }

    static void validateBootstrapInput(String usernameValue, String passwordValue, String realNameValue) {
        String username = usernameValue == null ? "" : usernameValue.trim();
        if (username.isEmpty() || username.length() > INITIAL_ADMIN_MAX_USERNAME_LENGTH) {
            throw new IllegalStateException("INITIAL_ADMIN_USERNAME 必须为 1 到 64 个字符");
        }
        if (passwordValue == null || passwordValue.length() < INITIAL_ADMIN_MIN_PASSWORD_LENGTH
                || passwordValue.getBytes(StandardCharsets.UTF_8).length > INITIAL_ADMIN_MAX_PASSWORD_UTF8_BYTES) {
            throw new IllegalStateException("INITIAL_ADMIN_PASSWORD 必须至少 12 位且不超过 72 个 UTF-8 字节");
        }
        if (realNameValue != null && realNameValue.length() > INITIAL_ADMIN_MAX_REAL_NAME_LENGTH) {
            throw new IllegalStateException("INITIAL_ADMIN_REAL_NAME 不能超过 64 个字符");
        }
    }

    /**
     * 数据库增量升级：检测并添加缺失的列
     */
    private void migrateDatabase() {
        try (Connection conn = dataSource.getConnection()) {
            addColumnIfMissing(conn, "t_migration_project", "src_schema", "VARCHAR(512) DEFAULT NULL",
                    "源Schema(多个逗号分隔)");
            addColumnIfMissing(conn, "t_migration_project", "dest_schema", "VARCHAR(512) DEFAULT NULL",
                    "目标Schema(多个逗号分隔)");
            addColumnIfMissing(conn, "t_migration_project", "create_table_strategy", "INT DEFAULT 1", null);

            addColumnIfMissing(conn, "t_migration_task", "time_field", "VARCHAR(128) DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "time_start", "VARCHAR(64) DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "time_end", "VARCHAR(64) DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "ignore_dup", "BOOLEAN NOT NULL DEFAULT FALSE", null);
            addColumnIfMissing(conn, "t_migration_task", "batch_interval_ms", "INT NOT NULL DEFAULT 0", null);
            addColumnIfMissing(conn, "t_migration_task", "last_pk_value", "VARCHAR(256) DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "checkpoint_time", "TIMESTAMP DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "failure_code", "VARCHAR(64) DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "failure_args", "TEXT DEFAULT NULL", null);
            addColumnIfMissing(conn, "t_migration_task", "execution_generation",
                    "BIGINT NOT NULL DEFAULT 0", "执行代次: 每次排队认领自增");

            ensureShardCheckpointTable(conn);
            ensureTypeMappingUniqueRule(conn);
        } catch (Exception e) {
            log.error("显式数据库升级失败，拒绝在未知 schema 状态下继续启动", e);
            throw new IllegalStateException("APP_SCHEMA_MIGRATION_ENABLED=true，但数据库升级失败", e);
        }
    }

    /** Creates the durable per-shard intent/checkpoint table for upgraded databases. */
    static void ensureShardCheckpointTable(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS t_migration_shard_ckpt ("
                    + "task_id BIGINT NOT NULL, "
                    + "shard_no INTEGER NOT NULL, "
                    + "lo_key VARCHAR(128) DEFAULT NULL, "
                    + "hi_key VARCHAR(128) DEFAULT NULL, "
                    + "last_pk_value VARCHAR(256) DEFAULT NULL, "
                    + "migrated_rows BIGINT DEFAULT 0, "
                    + "status INTEGER DEFAULT 1, "
                    + "update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                    + "PRIMARY KEY (task_id, shard_no))");
        }
    }

    /**
     * Adds the rule identity required for idempotent built-in seeds. Before the
     * index is created, only exact duplicate system seeds are removed. A custom
     * rule, or a system rule with a different priority, must be resolved by an
     * operator instead of being discarded during an upgrade.
     */
    static void ensureTypeMappingUniqueRule(Connection conn) throws SQLException {
        if (hasUniqueTypeMappingRule(conn)) {
            return;
        }

        int removedDuplicates = removeDuplicateSystemTypeMappings(conn);
        if (removedDuplicates > 0) {
            log.warn("数据库升级: 已移除 {} 条完全相同的系统类型映射种子，以创建唯一规则", removedDuplicates);
        }

        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE UNIQUE INDEX uk_type_mapping_rule ON t_type_mapping "
                    + "(src_db_type, dest_db_type, src_type, dest_type, is_system)");
            log.info("数据库升级: t_type_mapping 新增唯一规则 uk_type_mapping_rule");
        } catch (SQLException e) {
            log.error("无法为 t_type_mapping 创建唯一规则；未删除自定义规则或不同优先级的系统规则，请人工处理剩余冲突", e);
            throw e;
        }
    }

    /**
     * Keeps the lowest id for each semantically identical built-in seed. Audit
     * timestamps are intentionally excluded because repeated seed execution
     * legitimately gives identical rules different timestamps.
     */
    static int removeDuplicateSystemTypeMappings(Connection conn) throws SQLException {
        Map<SystemTypeMappingSeed, Long> retainedIds = new HashMap<>();
        List<SystemTypeMappingRow> duplicateRows = new ArrayList<>();
        try (PreparedStatement select = conn.prepareStatement(
                "SELECT id, src_db_type, dest_db_type, src_type, dest_type, priority "
                        + "FROM t_type_mapping WHERE is_system = 1 ORDER BY id");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                SystemTypeMappingSeed seed = new SystemTypeMappingSeed(
                        rows.getString("src_db_type"),
                        rows.getString("dest_db_type"),
                        rows.getString("src_type"),
                        rows.getString("dest_type"),
                        rows.getInt("priority"));
                Long previousId = retainedIds.putIfAbsent(seed, rows.getLong("id"));
                if (previousId != null) {
                    duplicateRows.add(new SystemTypeMappingRow(rows.getLong("id"), seed));
                }
            }
        }

        int removed = 0;
        try (PreparedStatement delete = conn.prepareStatement(
                "DELETE FROM t_type_mapping WHERE id = ? AND is_system = 1 "
                        + "AND src_db_type = ? AND dest_db_type = ? AND src_type = ? "
                        + "AND dest_type = ? AND priority = ?")) {
            for (SystemTypeMappingRow duplicate : duplicateRows) {
                delete.setLong(1, duplicate.id);
                delete.setString(2, duplicate.seed.srcDbType);
                delete.setString(3, duplicate.seed.destDbType);
                delete.setString(4, duplicate.seed.srcType);
                delete.setString(5, duplicate.seed.destType);
                delete.setInt(6, duplicate.seed.priority);
                removed += delete.executeUpdate();
            }
        }
        return removed;
    }

    private static boolean hasUniqueTypeMappingRule(Connection conn) throws SQLException {
        for (String tableName : identifierCandidates("t_type_mapping")) {
            Map<String, List<IndexColumn>> indexColumns = new HashMap<>();
            try (ResultSet indexes = conn.getMetaData().getIndexInfo(null, null, tableName, true, false)) {
                while (indexes.next()) {
                    if (indexes.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic
                            || indexes.getBoolean("NON_UNIQUE")) {
                        continue;
                    }
                    String indexName = indexes.getString("INDEX_NAME");
                    String columnName = indexes.getString("COLUMN_NAME");
                    if (indexName == null || columnName == null) {
                        continue;
                    }
                    List<IndexColumn> columns = indexColumns.get(indexName);
                    if (columns == null) {
                        columns = new ArrayList<>();
                        indexColumns.put(indexName, columns);
                    }
                    columns.add(new IndexColumn(indexes.getShort("ORDINAL_POSITION"), columnName));
                }
            }
            for (List<IndexColumn> columns : indexColumns.values()) {
                if (matchesTypeMappingUniqueColumns(columns)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesTypeMappingUniqueColumns(List<IndexColumn> columns) {
        String[] expectedColumns = {"src_db_type", "dest_db_type", "src_type", "dest_type", "is_system"};
        if (columns.size() != expectedColumns.length) {
            return false;
        }
        Collections.sort(columns, new Comparator<IndexColumn>() {
            @Override
            public int compare(IndexColumn left, IndexColumn right) {
                return Short.compare(left.position, right.position);
            }
        });
        for (int index = 0; index < expectedColumns.length; index++) {
            if (!expectedColumns[index].equalsIgnoreCase(columns.get(index).name)) {
                return false;
            }
        }
        return true;
    }

    private static String[] identifierCandidates(String identifier) {
        String upperCase = identifier.toUpperCase(Locale.ROOT);
        return identifier.equals(upperCase) ? new String[]{identifier} : new String[]{identifier, upperCase};
    }

    private void addColumnIfMissing(Connection conn, String tableName, String columnName, String definition,
                                    String postgresqlComment) throws Exception {
        if (columnExists(conn, tableName, columnName)) {
            return;
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + definition);
            log.info("数据库升级: {} 新增列 {}", tableName, columnName);
        }
        if (managementDatabasePlatform == ManagementDatabasePlatform.POSTGRESQL && postgresqlComment != null) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("COMMENT ON COLUMN " + tableName + "." + columnName + " IS '" + postgresqlComment + "'");
            }
        }
    }

    /** 检查指定表是否存在指定列 */
    private boolean columnExists(Connection conn, String tableName, String columnName) {
        try {
            for (String tableCandidate : identifierCandidates(tableName)) {
                for (String columnCandidate : identifierCandidates(columnName)) {
                    try (ResultSet rs = conn.getMetaData().getColumns(null, null, tableCandidate, columnCandidate)) {
                        if (rs.next()) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    private static final class SystemTypeMappingRow {
        private final long id;
        private final SystemTypeMappingSeed seed;

        private SystemTypeMappingRow(long id, SystemTypeMappingSeed seed) {
            this.id = id;
            this.seed = seed;
        }
    }

    private static final class SystemTypeMappingSeed {
        private final String srcDbType;
        private final String destDbType;
        private final String srcType;
        private final String destType;
        private final int priority;

        private SystemTypeMappingSeed(String srcDbType, String destDbType, String srcType, String destType,
                                      int priority) {
            this.srcDbType = srcDbType;
            this.destDbType = destDbType;
            this.srcType = srcType;
            this.destType = destType;
            this.priority = priority;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof SystemTypeMappingSeed)) {
                return false;
            }
            SystemTypeMappingSeed that = (SystemTypeMappingSeed) other;
            return priority == that.priority
                    && Objects.equals(srcDbType, that.srcDbType)
                    && Objects.equals(destDbType, that.destDbType)
                    && Objects.equals(srcType, that.srcType)
                    && Objects.equals(destType, that.destType);
        }

        @Override
        public int hashCode() {
            return Objects.hash(srcDbType, destDbType, srcType, destType, priority);
        }
    }

    private static final class IndexColumn {
        private final short position;
        private final String name;

        private IndexColumn(short position, String name) {
            this.position = position;
            this.name = name;
        }
    }
}
