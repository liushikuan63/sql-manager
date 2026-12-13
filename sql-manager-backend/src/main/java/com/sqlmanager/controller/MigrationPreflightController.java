package com.sqlmanager.controller;

import com.sqlmanager.common.i18n.I18nMessageService;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.service.MigrationConfiguration;
import com.sqlmanager.service.MigrationCreationService;
import com.sqlmanager.service.MigrationPreflightService;
import com.sqlmanager.service.MigrationProjectScope;
import org.springframework.web.bind.annotation.*;

/** Authenticated operators use the same configuration for read-only planning and checked creation. */
@RestController
@RequestMapping("/projects")
public class MigrationPreflightController {
    private final MigrationPreflightService preflight;
    private final MigrationCreationService creation;
    private final MigrationProjectScope scope;
    private final I18nMessageService messages;

    public MigrationPreflightController(MigrationPreflightService preflight, MigrationCreationService creation,
                                        MigrationProjectScope scope, I18nMessageService messages) {
        this.preflight = preflight; this.creation = creation; this.scope = scope; this.messages = messages;
    }

    /**
     * {@code projectId == null} is an ADMIN/DBA draft; otherwise the current membership row decides,
     * and the request source pair must equal the project's frozen binding (EXP-15A).
     */
    @PostMapping("/preflight")
    public Result<?> preflight(@RequestBody MigrationConfiguration configuration,
                               @RequestAttribute("userId") Long userId,
                               @RequestAttribute("role") String role) {
        try {
            scope.bind(configuration, userId, role);
            MigrationPreflightService.Report report = preflight.inspect(configuration);
            report.getChecks().forEach(this::localize);
            report.getTables().forEach(table -> table.getChecks().forEach(this::localize));
            return Result.success(report);
        }
        catch (MigrationPreflightService.Problem failure) { return Result.localizedFail(failure.getStatus(), failure.getMessage(), failure.getKey()); }
    }

    @PostMapping("/create-checked")
    public Result<?> create(@RequestBody MigrationCreationService.Request request, @RequestAttribute("userId") Long userId,
                            @RequestAttribute("role") String role) {
        try { return Result.success(creation.create(request, userId, role)); }
        catch (MigrationPreflightService.Problem failure) { return Result.localizedFail(failure.getStatus(), failure.getMessage(), failure.getKey()); }
    }

    private void localize(MigrationPreflightService.Check check) {
        check.setDetail(messages.get(check.getMessageKey(), check.getDetail(), check.getMessageArgs()));
    }
}
