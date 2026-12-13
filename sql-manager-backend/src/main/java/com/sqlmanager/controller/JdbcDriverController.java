package com.sqlmanager.controller;

import com.sqlmanager.common.driver.JdbcDriverInfo;
import com.sqlmanager.common.driver.JdbcDriverStore;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * JDBC 驱动管理（DBX-06）。
 *
 * <p>管理员可上传厂商提供的 JDBC 驱动 JAR；上传后数据源连接优先使用该驱动。驱动只存放在
 * 应用数据目录，不进入源码仓库或安装包。</p>
 */
@Slf4j
@RestController
@RequestMapping("/drivers")
@Api(tags = "JDBC 驱动管理")
@RequireRoles({"ADMIN"})
public class JdbcDriverController {

    @Autowired
    private JdbcDriverStore driverStore;

    @ApiOperation("查询全部 JDBC 产品的驱动状态")
    @GetMapping
    public Result<List<JdbcDriverInfo>> list() {
        return Result.success(driverStore.describeAll());
    }

    @ApiOperation("导入或替换某产品的 JDBC 驱动 JAR")
    @PostMapping("/{dbType}/import")
    public Result<JdbcDriverInfo> importDriver(@PathVariable String dbType,
                                               @RequestParam("file") MultipartFile file,
                                               @RequestParam(required = false) String driverClass,
                                               @RequestParam(required = false) String urlTemplate) {
        if (file == null || file.isEmpty()) {
            return Result.fail(400, "请选择驱动 JAR 文件");
        }
        if (file.getSize() > JdbcDriverStore.MAX_DRIVER_BYTES) {
            return Result.fail(400, "驱动 JAR 不能超过 "
                    + (JdbcDriverStore.MAX_DRIVER_BYTES / 1024 / 1024) + " MiB");
        }
        try {
            return Result.success(driverStore.importDriver(dbType, file.getOriginalFilename(),
                    file.getSize(), file.getInputStream(), driverClass, urlTemplate));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (Exception e) {
            log.error("导入 JDBC 驱动失败: dbType={}, file={}", dbType, file.getOriginalFilename(), e);
            return Result.fail(500, "导入驱动失败: " + e.getMessage());
        }
    }

    @ApiOperation("移除某产品已导入的 JDBC 驱动")
    @DeleteMapping("/{dbType}")
    public Result<String> removeDriver(@PathVariable String dbType) {
        try {
            boolean removed = driverStore.removeDriver(dbType);
            return removed ? Result.successMsg("驱动已移除") : Result.fail(404, "该产品没有导入驱动");
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }
}
