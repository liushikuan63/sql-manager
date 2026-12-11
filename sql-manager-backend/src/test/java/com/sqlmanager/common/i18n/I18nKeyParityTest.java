package com.sqlmanager.common.i18n;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EXP-15A: the Chinese and English catalogs must carry the same keys, and the project ACL keys must
 * exist in both. A missing key would silently fall back to the hard-coded Chinese message in an
 * English session.
 */
class I18nKeyParityTest {

    private static final String[] ACL_KEYS = {
            "project.notFound", "project.forbidden", "project.memberNotFound", "project.member.lastOwner",
            "project.member.revisionConflict", "project.member.idempotencyConflict", "project.member.requestPending",
            "project.member.invalidUser", "project.member.invalidRole", "project.member.invalidIdempotencyKey",
            "project.member.revisionRequired", "m3.actorInactive", "m3.projectIdNotAllowed"
    };

    @Test
    void bothCatalogsDeclareTheSameKeys() throws Exception {
        Properties zh = load("/i18n/messages_zh_CN.properties");
        Properties en = load("/i18n/messages_en_US.properties");

        Set<String> missingEnglish = new TreeSet<>(zh.stringPropertyNames());
        missingEnglish.removeAll(en.stringPropertyNames());
        Set<String> missingChinese = new TreeSet<>(en.stringPropertyNames());
        missingChinese.removeAll(zh.stringPropertyNames());

        assertTrue(missingEnglish.isEmpty(), "keys missing from en_US: " + missingEnglish);
        assertTrue(missingChinese.isEmpty(), "keys missing from zh_CN: " + missingChinese);
    }

    @Test
    void projectAclKeysExistInBothLanguages() throws Exception {
        Properties zh = load("/i18n/messages_zh_CN.properties");
        Properties en = load("/i18n/messages_en_US.properties");

        for (String key : ACL_KEYS) {
            assertTrue(zh.getProperty(key) != null && !zh.getProperty(key).trim().isEmpty(), "zh_CN: " + key);
            assertTrue(en.getProperty(key) != null && !en.getProperty(key).trim().isEmpty(), "en_US: " + key);
        }
    }

    private static Properties load(String resource) throws Exception {
        Properties properties = new Properties();
        try (InputStream stream = I18nKeyParityTest.class.getResourceAsStream(resource)) {
            assertTrue(stream != null, "missing resource: " + resource);
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
