package com.sqlmanager.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sqlmanager.entity.MigrationShardCkpt;
import org.apache.ibatis.annotations.Mapper;

/**
 * 迁移分片断点 Mapper（v3.19 单大表表内分片并行读）。
 */
@Mapper
public interface MigrationShardCkptMapper extends BaseMapper<MigrationShardCkpt> {
}
