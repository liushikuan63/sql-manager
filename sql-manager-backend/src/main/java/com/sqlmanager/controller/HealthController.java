package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查端点（v3.18 新增，不改变既有 API 契约）。
 * <p>
 * 完整路径 = server.servlet.context-path + spring.mvc.servlet.path + /health
 * = 默认 /sql-manager/api/health。供部署探活（start 脚本 / Nginx / 容器探针）使用。
 */
@Slf4j
@RestController
@Api(tags = "健康检查")
public class HealthController {

    @Autowired
    private com.sqlmanager.config.RuntimeExecutionGate executionGate;

    @Autowired
    private DataSource dataSource;

    @ApiOperation("健康检查")
    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        Map<String, Object> data = new HashMap<>();
        data.put("status", "UP");
        data.put("time", LocalDateTime.now().toString());
        return Result.success(data);
    }

    /**
     * 就绪检查：额外探测应用管理数据库是否可应答。
     *
     * <p>与 {@code /health} 的分工：存活探针只证明进程还活着，不能因为管理库短暂
     * 不可用就把实例杀掉；就绪探针才反映“现在能否接受业务请求”，因此这里用
     * HTTP 200/503 表达结论，供容器与负载均衡摘流。响应体只暴露 UP/DOWN，
     * 不返回连接串、账号或驱动诊断，避免公开端点泄露内部拓扑。</p>
     */
    @ApiOperation("就绪检查")
    @GetMapping("/health/ready")
    public ResponseEntity<Result<Map<String, Object>>> ready() {
        if (!executionGate.isReady() || !managementDatabaseReachable() || !executionGate.isReady()) {
            return ResponseEntity.status(503).body(Result.fail(503, "运行门禁未就绪或管理数据库不可用"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "UP");
        data.put("database", "UP");
        data.put("time", LocalDateTime.now().toString());
        return ResponseEntity.ok(Result.success(data));
    }

    /**
     * 管理库平台限定为 MySQL/PostgreSQL/H2，{@code SELECT 1} 在三者上都可用，
     * 且比依赖各驱动实现的 {@code Connection#isValid} 行为更可预期。
     */
    private boolean managementDatabaseReachable() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(2);
            try (ResultSet rows = statement.executeQuery("SELECT 1")) {
                return rows.next();
            }
        } catch (Exception e) {
            log.warn("就绪检查失败：管理数据库不可用（诊断详情未公开）");
            return false;
        }
    }
}
