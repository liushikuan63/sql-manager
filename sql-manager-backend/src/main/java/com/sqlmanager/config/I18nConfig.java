package com.sqlmanager.config;

import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.web.servlet.LocaleResolver;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Locale;

/** API language negotiation. Only supported locales are exposed to clients. */
@Configuration
public class I18nConfig {

    public static final Locale DEFAULT_LOCALE = Locale.SIMPLIFIED_CHINESE;
    public static final Locale ENGLISH_LOCALE = Locale.US;

    @Bean
    public MessageSource messageSource() {
        ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasename("classpath:i18n/messages");
        source.setDefaultEncoding("UTF-8");
        source.setFallbackToSystemLocale(false);
        source.setDefaultLocale(DEFAULT_LOCALE);
        return source;
    }

    @Bean
    public LocaleResolver localeResolver() {
        return new SupportedLocaleResolver();
    }

    /**
     * Normalizes regional variants to the two public API locales. This avoids a browser sending
     * en-GB or zh-HK and silently receiving an arbitrary JVM-system language.
     */
    private static final class SupportedLocaleResolver implements LocaleResolver {

        @Override
        public Locale resolveLocale(HttpServletRequest request) {
            String header = request.getHeader("Accept-Language");
            if (header == null || header.trim().isEmpty()) {
                return DEFAULT_LOCALE;
            }
            for (String item : header.split(",")) {
                String tag = item.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (tag.startsWith("en")) {
                    return ENGLISH_LOCALE;
                }
                if (tag.startsWith("zh")) {
                    return DEFAULT_LOCALE;
                }
            }
            return DEFAULT_LOCALE;
        }

        @Override
        public void setLocale(HttpServletRequest request, HttpServletResponse response, Locale locale) {
            // Language is request-scoped and supplied by Accept-Language; never persist it server-side.
        }
    }
}
