package com.sqlmanager.engine.ddl;

import com.sqlmanager.engine.metadata.model.TableMeta;

/**
 * DDL 生成器接口（策略模式）
 * 
 * 设计决策：
 * 参考中间表示层（IR）模式，每种目标数据库提供一个 DDLGenerator 实现。
 * 统一的 TableMeta 模型 → 目标数据库方言 DDL。
 * 
 * 各数据库 DDL 差异点：
 * - 自增主键：MySQL AUTO_INCREMENT / PG SERIAL / Oracle SEQUENCE+TRIGGER / SQL Server IDENTITY
 * - 注释语法：MySQL 内联 COMMENT / PG 独立 COMMENT ON 语句 / Oracle COMMENT ON
 * - 引号风格：MySQL 反引号 `` / PG+Oracle 双引号 "" / SQL Server 方括号 []
 * - 字符集声明：MySQL 在表级 CHARACTER SET / PG 在数据库级 / Oracle 在实例级
 * 
 * 参考最佳实践：
 * - JVS 低代码数据模型引擎的 DDL 生成逻辑
 * - EA (Enterprise Architect) 的 DDL Transformation
 */
public interface DDLGenerator {

    /**
     * 获取当前生成器支持的数据库类型
     */
    String getDbType();

    /**
     * 生成 CREATE TABLE DDL 语句
     * 
     * @param tableMeta 统一的表元数据模型（已经过类型映射转换）
     * @return 完整的 CREATE TABLE DDL 语句
     */
    String generateCreateTable(TableMeta tableMeta);

    /**
     * 生成索引创建语句
     * 
     * @param tableMeta 表元数据（包含索引定义）
     * @return 索引创建 DDL 列表（每条一个 CREATE INDEX 语句）
     */
    java.util.List<String> generateCreateIndexes(TableMeta tableMeta);

    /**
     * 根据冲突策略处理已存在的表
     *
     * 与项目级建表策略(createTableStrategy)的配合关系（由 TaskController 结构迁移阶段编排）：
     * - createTableStrategy=1 自动建表：目标表已存在时按 conflictStrategy 调用本方法（向后兼容）
     * - createTableStrategy=2 覆盖建表：无条件以 strategy=2 调用本方法（生成 DROP TABLE IF EXISTS + CREATE）
     * - createTableStrategy=3 跳过建表：不调用本方法，不执行任何 DDL
     * - createTableStrategy=4 仅当不存在时建表：目标表不存在时以 strategy=1 调用本方法（IF NOT EXISTS 语义）
     *
     * @param tableMeta 表元数据
     * @param strategy  冲突策略：1=跳过 2=覆盖(先删后建) 3=报错
     * @return 处理后的完整 DDL（可能包含 DROP + CREATE 或 IF NOT EXISTS）
     */
    String handleConflict(TableMeta tableMeta, int strategy);

    /**
     * 对列名/表名添加引号（防止关键字冲突）
     * 各数据库引号风格不同：MySQL 用反引号，PG/Oracle 用双引号，SQL Server 用方括号
     */
    String quoteIdentifier(String identifier);
}
