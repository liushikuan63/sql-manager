package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 数据校验报告控制器
 */
@Slf4j
@RestController
@RequestMapping("/validation")
@Api(tags = "数据校验")
public class ValidationController {

    @Autowired
    private ValidationReportMapper reportMapper;

    @ApiOperation("获取校验报告")
    @GetMapping("/{taskId}")
    public Result<ValidationReport> getReport(@PathVariable Long taskId) {
        ValidationReport report = reportMapper.selectOne(
                new LambdaQueryWrapper<ValidationReport>()
                        .eq(ValidationReport::getTaskId, taskId)
                        .orderByDesc(ValidationReport::getCreateTime)
                        .last("LIMIT 1"));
        return Result.success(report);
    }

    @ApiOperation("差异修复")
    @PostMapping("/{reportId}/repair")
    public Result<?> repair(@PathVariable Long reportId) {
        ValidationReport report = reportMapper.selectById(reportId);
        if (report == null) {
            return Result.fail(404, "校验报告不存在");
        }
        if (report.getResult() != null && report.getResult() == 1) {
            return Result.fail(400, "校验已通过，无需修复");
        }
        // 差异修复功能待实现（DiffRepairExecutor），当前仅支持占位
        log.info("差异修复任务已提交: reportId={}", reportId);
        return Result.success("修复任务已提交，当前版本仅支持行数比对，差异修复功能将在后续版本实现");
    }
}
