package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.entity.ValidationReport;
import com.sqlmanager.mapper.ValidationReportMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import com.sqlmanager.service.validation.ValidationJobService;
import com.sqlmanager.service.validation.ValidationReportView;

/**
 * 数据校验报告控制器
 */
@RestController
@RequestMapping("/validation")
@Api(tags = "数据校验")
public class ValidationController {

    @Autowired
    private ValidationReportMapper reportMapper;

    @Autowired(required = false)
    private I18nMessageService messages;

    @Autowired
    private ValidationJobService jobs;

    @ApiOperation("获取校验报告")
    @GetMapping("/{taskId}")
    public Result<ValidationReportView> getReport(@PathVariable Long taskId) {
        ValidationReport report = reportMapper.selectOne(
                new LambdaQueryWrapper<ValidationReport>()
                        .eq(ValidationReport::getTaskId, taskId)
                        .orderByDesc(ValidationReport::getCreateTime)
                        // 管理库时间精度可能只有秒；同秒报告仍须返回最后插入的执行结果。
                        .orderByDesc(ValidationReport::getId)
                        .last("LIMIT 1"));
        return Result.success(report == null ? null : jobs.view(report));
    }

    @GetMapping("/reports/{reportId}")
    public Result<?> getReportById(@PathVariable Long reportId) {
        ValidationReportView report = jobs.detail(reportId);
        return report == null ? Result.localizedFail(404, "校验报告不存在", "validation.reportNotFound") : Result.success(report);
    }

    @GetMapping("/tasks/{taskId}/reports")
    public Result<?> history(@PathVariable Long taskId, @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return Result.success(jobs.history(taskId, page, size));
    }

    @PostMapping("/reports/{reportId}/cancel")
    public Result<?> cancel(@PathVariable Long reportId) { return jobs.cancel(reportId); }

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
        // 尚未接入可追踪、可复验的修复任务；不能用成功响应或提交日志暗示目标数据已安排修复。
        String key = "validation.repairUnsupported";
        String fallback = "当前版本尚未实现差异修复，未提交任何修复任务。";
        return Result.localizedFail(501, messages == null ? fallback : messages.get(key, fallback), key);
    }
}
