package com.sqlmanager.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.entity.OperationLog;
import com.sqlmanager.mapper.OperationLogMapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 审计日志控制器
 */
@Slf4j
@RestController
@RequestMapping("/audit-logs")
@Api(tags = "审计日志")
@RequireRoles("ADMIN")
public class AuditLogController {

    @Autowired
    private OperationLogMapper logMapper;

    @ApiOperation("分页查询审计日志")
    @GetMapping
    public Result<?> list(@RequestParam(required = false) Long userId,
                          @RequestParam(required = false) String action,
                          @RequestParam(defaultValue = "1") Integer page,
                          @RequestParam(defaultValue = "20") Integer size) {
        Page<OperationLog> pageObj = new Page<>(page, size);
        LambdaQueryWrapper<OperationLog> wrapper = new LambdaQueryWrapper<>();
        if (userId != null) {
            wrapper.eq(OperationLog::getUserId, userId);
        }
        if (action != null && !action.isEmpty()) {
            wrapper.like(OperationLog::getAction, action);
        }
        wrapper.orderByDesc(OperationLog::getCreateTime);
        return Result.success(logMapper.selectPage(pageObj, wrapper));
    }
}
