package com.sqlmanager.engine.metadata;

import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;

/**
 * 达梦通用 JDBC 元数据采集器。
 *
 * <p>该 Bean 仅在运行时 classpath 中存在 {@code dm.jdbc.driver.DmDriver} 时注册。项目默认
 * 不携带达梦 JDBC 驱动，因此未安装驱动的部署中工厂不会把 DAMENG 声明为可采集；安装兼容驱动
 * 后才启用标准 JDBC 级别的表、列、主键和索引采集。达梦特有的对象属性不在此实现的保证范围内。</p>
 */
@Component
@ConditionalOnClass(name = "dm.jdbc.driver.DmDriver")
public class DamengMetadataExtractor extends GenericJdbcMetadataExtractor {

    @Override
    public String getDbType() {
        return "DAMENG";
    }
}
