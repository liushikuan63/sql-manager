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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private com.sqlmanager.service.audit.OperationEventService operationEventService;

    public void setJdbcTemplate(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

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

    @ApiOperation("查询不可变安全事件哈希链")
    @GetMapping("/events")
    public Result<Map<String, Object>> listEvents(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        int offset = (safePage - 1) * safeSize;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (jdbcTemplate == null) {
            return Result.fail(503, "AUDIT_STORE_UNAVAILABLE");
        }
        try {
            Long total = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM t_operation_event", Long.class);
            List<Map<String, Object>> records = jdbcTemplate.queryForList(
                    "SELECT * FROM t_operation_event ORDER BY sequence_no DESC LIMIT ? OFFSET ?", safeSize, offset);
            out.put("records", records);
            out.put("total", total == null ? 0L : total);
            return Result.success(out);
        } catch (Exception ex) {
            return Result.fail(503, "AUDIT_STORE_UNAVAILABLE: " + ex.getMessage());
        }
    }

    @ApiOperation("校验不可变审计事件哈希链完整性")
    @PostMapping("/events/verify")
    public Result<Map<String, Object>> verifyEventChain() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (operationEventService != null) {
            try {
                int verified = operationEventService.verify();
                out.put("valid", true);
                out.put("checkedCount", verified);
                out.put("mode", "CANONICAL_SHA256");
                return Result.success(out);
            } catch (com.sqlmanager.service.audit.AuditUnavailableException unavailable) {
                out.put("valid", false);
                out.put("checkedCount", 0);
                out.put("mode", "CANONICAL_SHA256");
                out.put("error", unavailable.getMessage());
                return Result.fail(503, "AUDIT_STORE_UNAVAILABLE: " + unavailable.getMessage());
            } catch (Exception ex) {
                out.put("valid", false);
                out.put("checkedCount", 0);
                out.put("mode", "CANONICAL_SHA256");
                out.put("error", ex.getMessage());
                return Result.success(out);
            }
        }
        if (jdbcTemplate == null) {
            out.put("valid", false);
            out.put("checkedCount", 0);
            out.put("error", "AUDIT_STORE_UNAVAILABLE");
            return Result.fail(503, "AUDIT_STORE_UNAVAILABLE");
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT sequence_no, event_id, prev_hash, event_hash FROM t_operation_event ORDER BY sequence_no ASC");
            String expectedPrev = null;
            int checked = 0;
            for (Map<String, Object> row : rows) {
                Object seqObj = row.containsKey("sequence_no") ? row.get("sequence_no") : row.get("SEQUENCE_NO");
                Object idObj = row.containsKey("event_id") ? row.get("event_id") : row.get("EVENT_ID");
                Object prevObj = row.containsKey("prev_hash") ? row.get("prev_hash") : row.get("PREV_HASH");
                Object hashObj = row.containsKey("event_hash") ? row.get("event_hash") : row.get("EVENT_HASH");
                String prevHash = prevObj == null ? "" : String.valueOf(prevObj);
                String eventHash = hashObj == null ? "" : String.valueOf(hashObj);
                if (expectedPrev != null && !expectedPrev.equals(prevHash)) {
                    out.put("valid", false);
                    out.put("checkedCount", checked);
                    out.put("brokenSequenceNo", seqObj);
                    out.put("brokenEventId", idObj);
                    return Result.success(out);
                }
                if (eventHash.isEmpty()) {
                    out.put("valid", false);
                    out.put("checkedCount", checked);
                    out.put("brokenSequenceNo", seqObj);
                    out.put("brokenEventId", idObj);
                    return Result.success(out);
                }
                expectedPrev = eventHash;
                checked++;
            }
            out.put("valid", true);
            out.put("checkedCount", checked);
        } catch (Exception ex) {
            out.put("valid", false);
            out.put("checkedCount", 0);
            out.put("error", ex.getMessage());
        }
        return Result.success(out);
    }
}
