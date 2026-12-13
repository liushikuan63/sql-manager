package com.sqlmanager;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * SQL 管理系统 - 跨库迁移工具
 *
 * 核心架构：源端抽取 → 中间转换 → 目标加载（参考金仓 KDT 三层架构）
 * - 元数据采集层：SPI 适配器模式，每种数据库独立实现 MetadataExtractor
 * - 类型映射引擎：基于优先级规则匹配（语义300 > 精确200 > 兜底100）
 * - DDL 生成层：统一元数据模型 → 目标方言 DDL
 * - 迁移执行引擎：JDBC 分批抽取 → 内存转换 → 批量写入 + 主键游标断点续传
 * - 数据校验引擎：行数比对 → 主键哈希 → 抽样字段
 */
@SpringBootApplication
@MapperScan("com.sqlmanager.mapper")
@EnableAsync
@EnableScheduling
public class SqlManagerApplication {

    public static void main(String[] args) {
        if (com.sqlmanager.config.ManagementGuardMaintenance.requested(args)) {
            int exit = com.sqlmanager.config.ManagementGuardMaintenance.run(args, System.getenv(), System.out);
            if (exit != 0) { System.exit(exit); }
            return;
        }
        SpringApplication.run(SqlManagerApplication.class, args);
    }
}
