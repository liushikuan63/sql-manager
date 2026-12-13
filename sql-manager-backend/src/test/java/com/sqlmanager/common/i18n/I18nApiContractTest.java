package com.sqlmanager.common.i18n;

import com.sqlmanager.common.exception.BusinessException;
import com.sqlmanager.common.exception.ErrorCode;
import com.sqlmanager.common.exception.GlobalExceptionHandler;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.I18nConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.LocaleResolver;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class I18nApiContractTest {

    @AfterEach
    void resetLocale() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    void versionedDatasourceGuardsHaveLocalizedMessagesInBothLanguages() {
        I18nConfig config = new I18nConfig();
        String[] keys = {"datasource.credentialVersionRequired", "datasource.credentialVersionTestUnsupported",
                "datasource.credentialVersionCopyUnsupported", "datasource.credentialVersionMetadataUnsupported"};
        for (String key : keys) {
            for (Locale locale : new Locale[]{Locale.US, Locale.SIMPLIFIED_CHINESE}) {
                LocaleContextHolder.setLocale(locale);
                Result<?> result = Result.localizedFail(409, key, key);
                new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                        .beforeBodyWrite(result, null, null, null, null, null);
                assertEquals(key, result.getMessageKey());
                org.junit.jupiter.api.Assertions.assertNotEquals(key, result.getMessage());
                if (Locale.US.equals(locale)) org.junit.jupiter.api.Assertions.assertFalse(result.getMessage().matches("(?s).*[\\u4e00-\\u9fff].*"));
                else org.junit.jupiter.api.Assertions.assertTrue(result.getMessage().matches("(?s).*[\\u4e00-\\u9fff].*"));
            }
        }
    }

    @Test
    void artifactAccessErrorsHaveActualChineseAndEnglishMessagesAndStableKeys() {
        I18nConfig config = new I18nConfig();
        String[] codes = {"ETL_AUTH_REQUIRED", "ETL_ARTIFACT_FORBIDDEN", "ETL_ARTIFACT_UNAVAILABLE",
                "ETL_REJECT_ARTIFACT_UNAVAILABLE", "ETL_REJECT_ARTIFACT_CORRUPT", "ETL_REJECT_ARTIFACT_CONFLICT",
                "ETL_SNAPSHOT_CORRUPT", "ETL_NOT_FOUND", "ETL_INVALID_ARGUMENT", "ETL_STORE_UNAVAILABLE",
                "ETL_FILE_OUTPUT_HOST_UNSUPPORTED", "ETL_RUNTIME_UNAVAILABLE", "ETL_INTERNAL_ERROR",
                "ETL_PREVIEW_NODE_UNSUPPORTED", "ETL_PREVIEW_BUDGET_INVALID", "ETL_PREVIEW_BUSY",
                "ETL_PREVIEW_FORBIDDEN", "ETL_IDEMPOTENCY_KEY_REQUIRED", "ETL_IDEMPOTENCY_CONFLICT",
                "ETL_REVISION_CONFLICT", "ETL_WORKER_NOT_CONFIGURED",
                "ETL_SCHEDULE_DEPENDENCY_CYCLE", "ETL_SCHEDULE_DEPENDENCY_BROKEN",
                "ETL_SCHEDULE_BACKFILL_INVALID", "ETL_SCHEDULE_BACKFILL_RANGE", "ETL_SCHEDULE_SLOT_LIMIT",
                "ETL_RUN_OUTCOME_UNRESOLVED", "ETL_RUN_RERUN_CONFLICT", "ETL_RUN_LINK_CONFLICT",
                "ETL_TARGET_RESERVED_BY_UNKNOWN",
                "ETL_NOTIFY_PAYLOAD_INVALID", "ETL_NOTIFY_OUTBOX_CORRUPT",
                "ETL_NOTIFY_CHANNEL_UNAVAILABLE", "ETL_NOTIFY_DEAD_LETTER",
                "ETL_WATERMARK_KEY_UNSUPPORTED", "ETL_WATERMARK_CONFLICT", "ETL_WATERMARK_STALE",
                "ETL_WRITE_MODE_UNAVAILABLE", "ETL_UPSERT_KEY_UNSUPPORTED", "ETL_UPSERT_DUPLICATE_KEY",
                "ETL_UPSERT_UNAVAILABLE", "ETL_CHECKPOINT_ABSENT", "ETL_CHECKPOINT_UNAVAILABLE",
                "ETL_CHECKPOINT_CORRUPT", "ETL_EVIDENCE_INVALID", "ETL_EVIDENCE_UNAVAILABLE",
                "ETL_EVIDENCE_CONFLICT", "ETL_EVIDENCE_NOT_FOUND", "ETL_EVIDENCE_INSUFFICIENT",
                "ETL_EVIDENCE_STALE", "ETL_RECONCILE_CONFLICT", "ETL_STATE_CONFLICT"};
        for (String code : codes) {
            for (Locale locale : new Locale[]{Locale.US, Locale.SIMPLIFIED_CHINESE}) {
                LocaleContextHolder.setLocale(locale);
                Result<?> result = Result.localizedFail(409, code, "etl.error." + code);
                new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                        .beforeBodyWrite(result, null, null, null, null, null);
                assertEquals("etl.error." + code, result.getMessageKey());
                org.junit.jupiter.api.Assertions.assertNotEquals(code, result.getMessage());
                org.junit.jupiter.api.Assertions.assertNotEquals(result.getMessageKey(), result.getMessage());
                org.junit.jupiter.api.Assertions.assertFalse(result.getMessage().trim().isEmpty());
                if (Locale.US.equals(locale)) org.junit.jupiter.api.Assertions.assertTrue(result.getMessage().matches("[\\x00-\\x7f]+"));
                else org.junit.jupiter.api.Assertions.assertTrue(result.getMessage().matches("(?s).*[\\u4e00-\\u9fff].*"));
            }
        }
    }

    @Test
    void normalizesRegionalAcceptLanguageAndKeepsAStableErrorKey() {
        I18nConfig config = new I18nConfig();
        LocaleResolver resolver = config.localeResolver();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Accept-Language", "en-GB,en;q=0.9");
        LocaleContextHolder.setLocale(resolver.resolveLocale(request));

        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ReflectionTestUtils.setField(handler, "messages", new I18nMessageService(config.messageSource()));
        Result<?> result = handler.handleBusinessException(new BusinessException(ErrorCode.CONCURRENCY_LIMIT));

        assertEquals("error.task.concurrency", result.getMessageKey());
        assertEquals("The maximum concurrent task limit has been reached", result.getMessage());
    }

    @Test
    void fallsBackToChineseForUnsupportedLanguage() {
        I18nConfig config = new I18nConfig();
        LocaleResolver resolver = config.localeResolver();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Accept-Language", "fr-FR,fr;q=0.9");
        LocaleContextHolder.setLocale(resolver.resolveLocale(request));

        String message = new I18nMessageService(config.messageSource())
                .get("auth.login.invalid", "fallback");

        assertEquals("用户名或密码错误", message);
    }

    @Test
    void localizesGenericSuccessResponsesWithAStableKey() {
        LocaleContextHolder.setLocale(Locale.US);
        I18nConfig config = new I18nConfig();
        Result<String> result = Result.success("payload");

        new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                .beforeBodyWrite(result, null, null, null, null, null);

        assertEquals("result.success", result.getMessageKey());
        assertEquals("Operation succeeded", result.getMessage());
        assertEquals("payload", result.getData());
    }

    @Test
    void localizesDependencyPlanningArgumentsForEnglishClients() {
        LocaleContextHolder.setLocale(Locale.US);
        I18nConfig config = new I18nConfig();
        Result<?> result = Result.localizedFail(409,
                "外键父表未纳入当前迁移项目，已拒绝执行: [public.accounts]",
                "task.dependencyPlan.externalParent", "[public.accounts]");

        new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                .beforeBodyWrite(result, null, null, null, null, null);

        assertEquals("task.dependencyPlan.externalParent", result.getMessageKey());
        assertEquals("A foreign-key parent table is outside this migration project, "
                        + "so destination parent data cannot be verified and execution was rejected: "
                        + "[public.accounts]",
                result.getMessage());
    }

    @Test
    void localizesCommitReconciliationGuardForEnglishClients() {
        LocaleContextHolder.setLocale(Locale.US);
        I18nConfig config = new I18nConfig();
        Result<?> result = Result.localizedFail(409,
                "目标库状态尚未核对，禁止启动；请先人工核对目标表和断点",
                "task.commitReconciliation.startRequired");

        new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                .beforeBodyWrite(result, null, null, null, null, null);

        assertEquals("task.commitReconciliation.startRequired", result.getMessageKey());
        assertEquals("The destination state has not been reconciled. Starting is blocked; "
                        + "review the destination table and checkpoint first",
                result.getMessage());
    }

    @Test
    void localizesReferencedDataSourceIdentityGuardWithArguments() {
        LocaleContextHolder.setLocale(Locale.US);
        I18nConfig config = new I18nConfig();
        Result<?> result = Result.localizedFail(409,
                "该数据源已被 2 个迁移项目引用；只能修改名称。请复制数据源并为新连接创建新项目",
                "datasource.connectionImmutable", 2L);

        new ResultLocalizationAdvice(new I18nMessageService(config.messageSource()))
                .beforeBodyWrite(result, null, null, null, null, null);

        assertEquals("datasource.connectionImmutable", result.getMessageKey());
        assertEquals("This data source is referenced by 2 migration project(s). Only its name can be "
                        + "changed. Copy it and create a new project for different connection settings",
                result.getMessage());
    }
}
