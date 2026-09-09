package com.sqlmanager.common.i18n;

import org.springframework.context.MessageSource;
import org.springframework.stereotype.Component;
import org.springframework.context.i18n.LocaleContextHolder;

/** Resolves user-facing API messages from the request locale without translating stored technical data. */
@Component
public class I18nMessageService {

    private final MessageSource messageSource;

    public I18nMessageService(MessageSource messageSource) {
        this.messageSource = messageSource;
    }

    public String get(String key, String fallback, Object... args) {
        return messageSource.getMessage(key, args, fallback, LocaleContextHolder.getLocale());
    }
}
