package com.sqlmanager.config;

import com.sqlmanager.entity.MigrationConfig;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.MigrationConfigMapper;
import com.sqlmanager.mapper.SysUserMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import cn.hutool.crypto.digest.BCrypt;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 应用启动后自动初始化数据
 * - 重置默认用户密码为 CHANGE_ME_ADMIN_PASSWORD
 * - 确保种子数据就绪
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

    @Override
    public void run(String... args) {
        // 数据库升级：为已存在的 t_migration_project 添加新列
        migrateDatabase();

        // 重置默认用户密码为 CHANGE_ME_ADMIN_PASSWORD
        String hashedPassword = BCrypt.hashpw("CHANGE_ME_ADMIN_PASSWORD", BCrypt.gensalt());
        String[] defaultUsers = {"admin", "dba", "viewer"};
        for (String username : defaultUsers) {
            SysUser user = userMapper.selectOne(
                    new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
            if (user != null) {
                user.setPassword(hashedPassword);
                userMapper.updateById(user);
                log.info("已重置用户 [{}] 的密码为 CHANGE_ME_ADMIN_PASSWORD", username);
            }
        }

        // 打印配置数量
        Long configCount = configMapper.selectCount(null);
        log.info("系统配置项数量: {}", configCount);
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
