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

    @Override
    public void run(String... args) {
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
}
