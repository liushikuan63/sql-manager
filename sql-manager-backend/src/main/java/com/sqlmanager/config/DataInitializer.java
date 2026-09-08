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
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 应用启动后自动初始化数据
 * - 按显式开关执行兼容性 schema 升级
 * - 按显式开关创建一次性的初始管理员账号
 */
@Slf4j
@Component
public class DataInitializer implements CommandLineRunner {

    @Autowired
    private SysUserMapper userMapper;

    @Autowired
    private MigrationConfigMapper configMapper;

    @Autowired
    private DataSource dataSource;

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
        if (initialAdminUsername == null || initialAdminUsername.trim().isEmpty()
                || initialAdminPassword == null || initialAdminPassword.length() < 12) {
            throw new IllegalStateException(
                    "启用初始管理员创建时，INITIAL_ADMIN_USERNAME 必须非空且 INITIAL_ADMIN_PASSWORD 至少 12 位");
        }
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
        userMapper.insert(administrator);
        log.info("已创建一次性初始管理员 [{}]；请在完成部署后关闭 APP_BOOTSTRAP_ENABLED", username);
    }

    /**
     * 数据库增量升级：检测并添加缺失的列
     */
    private void migrateDatabase() {
        try (Connection conn = dataSource.getConnection()) {
            // 检查并添加 src_schema 列
            if (!columnExists(conn, "t_migration_project", "src_schema")) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("ALTER TABLE t_migration_project ADD COLUMN src_schema VARCHAR(512) DEFAULT NULL");
                    log.info("数据库升级: t_migration_project 新增列 src_schema");
                }
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("COMMENT ON COLUMN t_migration_project.src_schema IS '源Schema(多个逗号分隔)'");
                }
            }
            // 检查并添加 dest_schema 列
            if (!columnExists(conn, "t_migration_project", "dest_schema")) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("ALTER TABLE t_migration_project ADD COLUMN dest_schema VARCHAR(512) DEFAULT NULL");
                    log.info("数据库升级: t_migration_project 新增列 dest_schema");
                }
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("COMMENT ON COLUMN t_migration_project.dest_schema IS '目标Schema(多个逗号分隔)'");
                }
            }
        } catch (Exception e) {
            log.warn("数据库升级检查失败: {}", e.getMessage());
        }
    }

    /** 检查指定表是否存在指定列 */
    private boolean columnExists(Connection conn, String tableName, String columnName) {
        try (ResultSet rs = conn.getMetaData().getColumns(null, null, tableName, columnName)) {
            return rs.next();
        } catch (Exception e) {
            return false;
        }
    }
}
