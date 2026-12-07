package com.sqlmanager.common.i18n;

import com.sqlmanager.common.result.Result;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** Resolves stable Result message keys after the request locale has been selected. */
@RestControllerAdvice
public class ResultLocalizationAdvice implements ResponseBodyAdvice<Object> {

    private final I18nMessageService messages;

    public ResultLocalizationAdvice(I18nMessageService messages) {
        this.messages = messages;
    }

    @Override
    public boolean supports(MethodParameter returnType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  org.springframework.http.server.ServerHttpRequest request,
                                  org.springframework.http.server.ServerHttpResponse response) {
        if (body instanceof Result) {
            Result<?> result = (Result<?>) body;
            if (result.getMessageKey() != null && !result.getMessageKey().trim().isEmpty()
                    && result.getMessage() != null) {
                result.setMessage(messages.get(result.getMessageKey(), result.getMessage(), result.getMessageArgs()));
            }
        }
        return body;
    }
}
