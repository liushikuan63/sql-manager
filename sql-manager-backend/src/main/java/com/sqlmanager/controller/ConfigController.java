package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.entity.MigrationConfig;
import com.sqlmanager.mapper.MigrationConfigMapper;
import com.sqlmanager.service.audit.OperationEventService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 系统配置控制器
 */
@Slf4j
@RestController
@RequestMapping("/configs")
@Api(tags = "系统配置管理")
public class ConfigController {

    @Autowired
    private MigrationConfigMapper configMapper;

    @Autowired
    private OperationEventService audit;

    @ApiOperation("获取所有配置项")
    @GetMapping
    public Result<List<MigrationConfig>> list() {
        List<MigrationConfig> list = configMapper.selectList(
                new LambdaQueryWrapper<MigrationConfig>().orderByAsc(MigrationConfig::getId));
        return Result.success(list);
    }

    @ApiOperation("更新配置项")
    @PutMapping("/{configKey}")
    @RequireRoles("ADMIN")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result<?> update(@PathVariable String configKey, @RequestBody Map<String, String> body,
                            @RequestAttribute("userId") Long actorId) {
        String configValue = body.get("configValue");
        if (configValue == null) {
            return Result.fail(400, "配置值不能为空");
        }
        MigrationConfig config = configMapper.selectOne(
                new LambdaQueryWrapper<MigrationConfig>().eq(MigrationConfig::getConfigKey, configKey));
        if (config == null) {
            return Result.fail(404, "配置项不存在");
        }
        config.setConfigValue(configValue);
        if (configMapper.updateById(config) != 1) {
            return Result.fail(404, "配置项不存在");
        }
        audit.append(actorId, "CONFIG_UPDATE", "CONFIG", config.getId().toString(), Collections.emptyMap());
        return Result.success("更新成功");
    }
}
