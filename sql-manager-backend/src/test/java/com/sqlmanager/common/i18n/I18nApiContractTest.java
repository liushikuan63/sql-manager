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
}
