package com.sqlmanager.service.etl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EtlHttpPolicyTest {
    @Test
    void blankConfigurationDisablesOnlyHttpPolicy() {
        for (String configuration : new String[]{null, "", " \t\r\n", "  "}) {
            EtlHttpPolicy policy = new EtlHttpPolicy(configuration);
            assertFailure("ETL_HTTP_DISABLED", 422, () -> policy.freeze("https://api.example/data"));
            assertFailure("ETL_HTTP_DISABLED", 422, () -> policy.freeze(null));
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409,
                    () -> policy.bootstrap("https://api.example/data", "https://api.example/",
                            "http-public-v1", EtlJdbcCompiler.hash("[]")));
        }
    }

    @Test
    void canonicalizesSchemeHostAndDefaultPorts() {
        EtlHttpPolicy policy = new EtlHttpPolicy("HTTPS://API.EXAMPLE:443,HTTP://OTHER.EXAMPLE:80/");
        Map<String, Object> https = policy.freeze("HTTPS://API.EXAMPLE:443");
        assertEquals("https://api.example/", https.get("url"));
        assertEquals("https://api.example/", https.get("origin"));
        Map<String, Object> http = policy.freeze("HTTP://OTHER.EXAMPLE:80/data");
        assertEquals("http://other.example/data", http.get("url"));
        assertEquals("http://other.example/", http.get("origin"));
    }

    @Test
    void preservesRawPathAndQueryWithoutDoubleEncoding() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        String suffix = "/a%2Fb/%25/%7e/../data?q=a%2Bb+%252f&next=%2F";
        Map<String, Object> frozen = policy.freeze("HTTPS://API.EXAMPLE:443" + suffix);
        assertEquals("https://api.example" + suffix, frozen.get("url"));
        assertEquals("https://api.example/", frozen.get("origin"));
    }

    @Test
    void encodesUnicodePathAndQueryAsAscii() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        assertEquals("https://api.example/caf%C3%A9?q=%C3%A9",
                policy.freeze("https://api.example/café?q=é").get("url"));
    }

    @Test
    void preservesAnEmptyQueryAndSuppliesRootPath() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        assertEquals("https://api.example/?", policy.freeze("https://api.example?").get("url"));
        assertEquals("https://api.example/?x=%2f", policy.freeze("https://api.example?x=%2f").get("url"));
    }

    @Test
    void rejectsCredentialQueryKeysIncludingEncodedAndSignedUrlVariants() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String query : Arrays.asList("token=secret-sentinel", "ACCESS_TOKEN=secret-sentinel", "api-key=secret-sentinel",
                "api_key=secret-sentinel", "client.secret=secret-sentinel", "authorization=secret-sentinel", "key=secret-sentinel",
                "q=public&password=secret-sentinel", "q=public;sig=secret-sentinel", "session_id=secret-sentinel",
                "X-Amz-Credential=secret-sentinel", "X-Amz-Signature=secret-sentinel", "GoogleAccessId=secret-sentinel",
                "%74oken=secret-sentinel", "%2574oken=secret-sentinel", "api%255fkey=secret-sentinel", "secret-sentinel=value")) {
            String url = "https://api.example/data?" + query;
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(url));
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> EtlHttpPolicy.persistenceUrl(url));
        }
        Map<String, Object> frozen = policy.freeze("https://api.example/data?page=2&filter=%C3%A9");
        assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> policy.bootstrap("https://api.example/data?token=secret-sentinel",
                (String) frozen.get("origin"), (String) frozen.get("policyId"), (String) frozen.get("policyHash")));
        assertEquals("https://api.example/data?page=2&filter=%C3%A9", frozen.get("url"));
    }

    @Test
    void hashesOnlySortedCanonicalOrigins() {
        EtlHttpPolicy first = new EtlHttpPolicy(
                "https://z.example:8443,http://b.example:80,HTTPS://A.EXAMPLE:443/");
        EtlHttpPolicy second = new EtlHttpPolicy(
                "https://a.example,http://b.example/,https://z.example:8443/");
        String expected = EtlJdbcCompiler.hash(
                "[\"http://b.example/\",\"https://a.example/\",\"https://z.example:8443/\"]");
        assertTrue(expected.matches("[0-9a-f]{64}"));
        assertEquals(expected, first.freeze("https://a.example/data?page=one").get("policyHash"));
        assertEquals(expected, second.freeze("HTTPS://A.EXAMPLE:443/other?page=two").get("policyHash"));
        assertEquals(expected, first.freeze("http://b.example/anything").get("policyHash"));
    }

    @Test
    void acceptsWhitespaceAroundConfiguredOrigins() {
        EtlHttpPolicy policy = new EtlHttpPolicy(
                " \tHTTPS://API.EXAMPLE:443/ \r\n,  http://other.example  ");
        assertEquals("https://api.example/", policy.freeze("https://api.example").get("origin"));
        assertEquals("http://other.example/", policy.freeze("http://other.example").get("origin"));
    }

    @Test
    void rejectsDuplicateNormalizedOrigins() {
        for (String configuration : new String[]{
                "https://api.example,https://api.example/",
                "https://api.example/,HTTPS://API.EXAMPLE:443",
                "http://api.example:80,http://api.example/",
                "https://8.8.8.8,https://8.8.8.8:443/"}) {
            assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(configuration));
        }
    }

    @Test
    void rejectsDuplicateExpandedIpv6Origins() {
        assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(
                "https://[2606:4700::1111],https://[2606:4700:0:0:0:0:0:1111]:443/"));
    }

    @Test
    void rejectsEmptyEntriesAndNonOriginConfigurations() {
        for (String configuration : new String[]{
                ",", ",https://api.example", "https://api.example,", "https://api.example, ,http://other.example",
                "https://api.example/data", "https://api.example/./", "https://api.example//",
                "https://api.example?", "https://api.example/?secret-sentinel=value",
                "https://api.example/#", "https://api.example/#secret-sentinel",
                "https://user:secret-sentinel@api.example/", "https://api.example%2e/",
                "https://localhost", "https://*.example", "ftp://api.example/", "//api.example/",
                "https://api.example:0/", "https://api.example:65536/", "\0", "https://api.example/\0"}) {
            assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(configuration));
        }
    }

    @Test
    void supportsExactlyThirtyTwoOriginsButRejectsThirtyThree() {
        EtlHttpPolicy policy = new EtlHttpPolicy(configuredOrigins(32));
        Map<String, Object> frozen = policy.freeze("https://host31.example/data");
        List<?> origins = (List<?>) bootstrap(policy, frozen).get("allowedOrigins");
        assertEquals(32, origins.size());
        assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(configuredOrigins(33)));
    }

    @Test
    void freezesOnlyTheFourContractFields() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        Map<String, Object> frozen = policy.freeze("https://api.example/data?page=1");
        assertEquals(new HashSet<>(Arrays.asList("url", "origin", "policyId", "policyHash")), frozen.keySet());
        assertEquals("http-public-v1", frozen.get("policyId"));
        assertEquals("https://api.example/data?page=1", frozen.get("url"));
        for (Object value : frozen.values()) assertTrue(value instanceof String);
    }

    @Test
    void authorizesOnlyTheExactSchemeHostAndPort() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example:8443");
        assertEquals("https://api.example:8443/", policy.freeze("HTTPS://API.EXAMPLE:8443/data").get("origin"));
        for (String url : new String[]{
                "http://api.example:8443/data", "https://api.example:8444/data", "https://api.example/data",
                "http://api.example/data", "https://sub.api.example:8443/data",
                "https://api.example.evil:8443/data"}) {
            assertFailure("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422, () -> policy.freeze(url));
        }
    }

    @Test
    void distinguishesDefaultPortsOfDifferentSchemes() {
        EtlHttpPolicy https = new EtlHttpPolicy("https://api.example");
        EtlHttpPolicy http = new EtlHttpPolicy("http://api.example");
        assertEquals("https://api.example/", https.freeze("https://api.example:443/data").get("origin"));
        assertEquals("http://api.example/", http.freeze("http://api.example:80/data").get("origin"));
        assertFailure("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422, () -> https.freeze("https://api.example:80/"));
        assertFailure("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422, () -> https.freeze("http://api.example:443/"));
        assertFailure("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422, () -> http.freeze("http://api.example:443/"));
        assertFailure("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422, () -> http.freeze("https://api.example:80/"));
    }

    @Test
    void supportsLowestAndHighestNonDefaultPorts() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example:1,https://api.example:65535");
        assertEquals("https://api.example:1/", policy.freeze("https://api.example:1").get("origin"));
        assertEquals("https://api.example:65535/", policy.freeze("https://api.example:65535").get("origin"));
    }

    @Test
    void rejectsMalformedAndInjectedUrlsWithoutEchoingInput() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String url : new String[]{
                null, "", " ", " https://api.example/", "https://api.example/ ", "//api.example/",
                "ftp://api.example/", "https:secret-sentinel", "https:///data", "https://",
                "https://user:secret-sentinel@api.example/", "https://@api.example/",
                "https://api.example/#", "https://api.example/#secret-sentinel",
                "https://api.example%2f.evil/", "https://%61pi.example/", "https://api.example:/",
                "https://api.example:0/", "https://api.example:65536/", "https://api.example:0443/",
                "https://api.example:+443/", "https://api.example:-1/", "https://api.example:999999999999/",
                "https://api.example\\@evil.example/", "https://api.example/%zz",
                "https://api.example/\r\nX-Etl: secret-sentinel", "https://api.example/\0",
                "https://api.example/?x=secret-sentinel\n", "https://bücher.example/"}) {
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(url));
        }
    }

    @Test
    void rejectsInvalidDnsLabelsAndLegacyNumericHosts() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String host : new String[]{
                "localhost", "api_example.com", "api..example", "-api.example", "api-.example",
                "api.example.", ".api.example", repeat('a', 64) + ".example",
                repeat('a', 63) + "." + repeat('b', 63) + "." + repeat('c', 63) + "." + repeat('d', 62),
                "2130706433", "127.1", "0177.0.0.1", "0x7f000001", "0x7f.0.0.1",
                "0x8.0x8.0x8.0x8", "8.008.8.8", "8.8.8.256", "8.8.8.8.8"}) {
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze("https://" + host + "/"));
        }
    }

    @Test
    void acceptsMaximalDnsNamesAndAsciiPunycode() {
        String host = repeat('a', 63) + "." + repeat('b', 63) + "." + repeat('c', 63) + "." + repeat('d', 61);
        assertEquals(253, host.length());
        String origin = "https://" + host + "/";
        assertEquals(origin, new EtlHttpPolicy(origin).freeze(origin).get("origin"));
        EtlHttpPolicy policy = new EtlHttpPolicy("https://xn--bcher-kva.example");
        assertEquals("https://xn--bcher-kva.example/",
                policy.freeze("HTTPS://XN--BCHER-KVA.EXAMPLE:443").get("origin"));
    }

    @Test
    void rejectsBlockedIpv4LiteralsInRequestsAndConfiguration() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String host : new String[]{
                "0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.169.254", "172.16.0.1",
                "192.0.0.1", "192.0.2.1", "192.31.196.1", "192.52.193.1", "192.88.99.1", "192.168.0.1",
                "192.175.48.1", "198.18.0.1", "198.19.255.255", "198.51.100.1", "203.0.113.1",
                "224.0.0.1", "240.0.0.1", "255.255.255.255", "168.63.129.16"}) {
            String url = "https://" + host + "/";
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(url));
            assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(url));
        }
    }

    @Test
    void rejectsBlockedIpv6LiteralsInRequestsAndConfiguration() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String host : new String[]{
                "::", "::1", "fc00::1", "fe80::1", "ff02::1", "2001::1", "2001:20::1", "2001:db8::1",
                "2002:808:808::1", "2620:4f:8000::1", "3ffe::1", "3fff::1", "4000::1"}) {
            String url = "https://[" + host + "]/";
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(url));
            assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(url));
        }
    }

    @Test
    void rejectsScopedMappedAndDottedIpv6Literals() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        for (String host : new String[]{
                "2606:4700::1111%25eth0", "2606:4700::1111%251", "::ffff:808:808", "::ffff:8.8.8.8",
                "2606:4700::1.1.1.1", "2606:4700::gggg"}) {
            String url = "https://[" + host + "]/";
            assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(url));
            assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(url));
        }
    }

    @Test
    void acceptsAndCanonicalizesPublicIpLiterals() {
        EtlHttpPolicy policy = new EtlHttpPolicy("HTTP://8.8.8.8:80,HTTPS://[2606:4700:4700::ABCD]:443");
        assertEquals("http://8.8.8.8/data", policy.freeze("http://8.8.8.8:80/data").get("url"));
        Map<String, Object> ipv6 = policy.freeze("https://[2606:4700:4700:0:0:0:0:abcd]/data");
        assertEquals("https://[2606:4700:4700:0:0:0:0:abcd]/data", ipv6.get("url"));
        assertEquals("https://[2606:4700:4700:0:0:0:0:abcd]/", ipv6.get("origin"));
    }

    @Test
    void acceptsPublicAddressesAtDeniedCidrBoundaries() {
        for (String host : new String[]{
                "100.63.255.255", "100.128.0.0", "172.15.255.255", "172.32.0.0", "192.31.195.255",
                "192.31.197.0", "198.17.255.255", "198.20.0.0", "223.255.255.255", "168.63.129.15",
                "168.63.129.17", "[2001:200::1]"}) {
            String url = "https://" + host + "/";
            EtlHttpPolicy policy = new EtlHttpPolicy(url);
            assertEquals("http-public-v1", policy.freeze(url).get("policyId"));
        }
    }

    @Test
    void enforcesBothInputAndAsciiOutputLengthLimits() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        String prefix = "https://api.example/";
        String maximum = prefix + repeat('a', 4096 - prefix.length());
        assertEquals(maximum, policy.freeze(maximum).get("url"));
        assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(maximum + "a"));
        String expanded = prefix + repeat('é', 1000);
        assertTrue(expanded.length() < 4096);
        assertFailure("ETL_HTTP_URL_INVALID", 422, () -> policy.freeze(expanded));
        assertFailure("ETL_HTTP_POLICY_INVALID", 503, () -> new EtlHttpPolicy(maximum + "a"));
    }

    @Test
    void doesNotResolveDnsNamesOrPromoteQueryOptionsToCapabilities() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://unresolvable-etl-policy-test.invalid");
        String url = "https://unresolvable-etl-policy-test.invalid/data"
                + "?allowPrivate=true&proxy=http%3A%2F%2F127.0.0.1&tls=false&hint=secret-sentinel&origins=*";
        Map<String, Object> frozen = policy.freeze(url);
        assertEquals(url, frozen.get("url"));
        Map<String, Object> replay = bootstrap(policy, frozen);
        assertEquals(new HashSet<>(Arrays.asList("policyId", "policyHash", "allowedOrigins")), replay.keySet());
        assertEquals(Arrays.asList("https://unresolvable-etl-policy-test.invalid/"), replay.get("allowedOrigins"));
        assertFalse(replay.toString().contains("secret-sentinel"));
    }

    @Test
    void bootstrapsOnlyCurrentPolicyWithSortedOrigins() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://z.example,http://a.example:8080,https://api.example");
        Map<String, Object> frozen = policy.freeze("https://api.example/data?page=one");
        Map<String, Object> replay = policy.bootstrap("HTTPS://API.EXAMPLE:443/another?page=two",
                (String) frozen.get("origin"), (String) frozen.get("policyId"), (String) frozen.get("policyHash"));
        assertEquals(new HashSet<>(Arrays.asList("policyId", "policyHash", "allowedOrigins")), replay.keySet());
        assertEquals("http-public-v1", replay.get("policyId"));
        assertEquals(frozen.get("policyHash"), replay.get("policyHash"));
        assertEquals(Arrays.asList("http://a.example:8080/", "https://api.example/", "https://z.example/"),
                replay.get("allowedOrigins"));
        assertFalse(replay.toString().contains("secret-sentinel"));
    }

    @Test
    void acceptsEquivalentConfigurationDuringReplay() {
        EtlHttpPolicy original = new EtlHttpPolicy("https://api.example,http://other.example:8080");
        Map<String, Object> frozen = original.freeze("https://api.example/data");
        EtlHttpPolicy equivalent = new EtlHttpPolicy("HTTP://OTHER.EXAMPLE:8080/, HTTPS://API.EXAMPLE:443/");
        assertEquals(bootstrap(original, frozen), bootstrap(equivalent, frozen));
    }

    @Test
    void changingAnyAuthorizedOriginInvalidatesReplay() {
        EtlHttpPolicy original = new EtlHttpPolicy("https://api.example,https://other.example");
        Map<String, Object> frozen = original.freeze("https://api.example/data");
        for (String configuration : new String[]{
                "https://api.example", "https://api.example,https://other.example,https://extra.example",
                "https://api.example,http://other.example", "https://api.example,https://other.example:8443"}) {
            EtlHttpPolicy changed = new EtlHttpPolicy(configuration);
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> bootstrap(changed, frozen));
        }
    }

    @Test
    void revokingOrDisablingPolicyInvalidatesReplay() {
        EtlHttpPolicy original = new EtlHttpPolicy("https://api.example,https://other.example");
        Map<String, Object> frozen = original.freeze("https://api.example/data");
        for (String configuration : new String[]{"https://other.example", "", " \t\n", null}) {
            EtlHttpPolicy changed = new EtlHttpPolicy(configuration);
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> bootstrap(changed, frozen));
        }
    }

    @Test
    void rejectsTamperedMetadataDuringReplay() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        Map<String, Object> frozen = policy.freeze("https://api.example/data");
        String url = (String) frozen.get("url");
        String origin = (String) frozen.get("origin");
        String id = (String) frozen.get("policyId");
        String hash = (String) frozen.get("policyHash");
        for (String forgedId : new String[]{null, "", "HTTP-PUBLIC-V1", "http-public-v2"}) {
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> policy.bootstrap(url, origin, forgedId, hash));
        }
        for (String forgedHash : new String[]{null, "", repeat('0', 64), hash.toUpperCase(Locale.ROOT)}) {
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> policy.bootstrap(url, origin, id, forgedHash));
        }
        for (String forgedOrigin : new String[]{
                null, "", "https://API.EXAMPLE/", "https://api.example", "https://api.example:443/",
                "https://other.example/"}) {
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> policy.bootstrap(url, forgedOrigin, id, hash));
        }
    }

    @Test
    void mapsInvalidOrUnauthorizedReplayUrlsToPolicyChanged() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example");
        Map<String, Object> frozen = policy.freeze("https://api.example/data");
        for (String url : new String[]{
                null, "", "https://other.example/data", "http://api.example/data", "https://127.0.0.1/data",
                "https://user:secret-sentinel@api.example/data", "https://api.example/#secret-sentinel"}) {
            assertFailure("ETL_HTTP_POLICY_CHANGED", 409, () -> policy.bootstrap(url,
                    (String) frozen.get("origin"), (String) frozen.get("policyId"), (String) frozen.get("policyHash")));
        }
    }

    @Test
    void returnsDeeplyImmutableFreezeAndBootstrapCollections() {
        EtlHttpPolicy policy = new EtlHttpPolicy("https://api.example,https://other.example");
        Map<String, Object> frozen = policy.freeze("https://api.example/data");
        assertThrows(UnsupportedOperationException.class, () -> frozen.put("origin", "https://other.example/"));
        assertThrows(UnsupportedOperationException.class, () -> frozen.entrySet().iterator().next().setValue("tampered"));
        assertThrows(UnsupportedOperationException.class, () -> frozen.keySet().clear());
        Map<String, Object> replay = bootstrap(policy, frozen);
        assertThrows(UnsupportedOperationException.class, () -> replay.put("policyId", "tampered"));
        assertThrows(UnsupportedOperationException.class, () -> replay.entrySet().iterator().next().setValue("tampered"));
        List<?> origins = (List<?>) replay.get("allowedOrigins");
        assertThrows(UnsupportedOperationException.class, () -> origins.add(null));
        assertThrows(UnsupportedOperationException.class, () -> origins.set(0, null));
        assertThrows(UnsupportedOperationException.class, origins::clear);
        assertEquals(Arrays.asList("https://api.example/", "https://other.example/"), origins);
        assertEquals(replay, bootstrap(policy, frozen));
        assertEquals("https://api.example/", frozen.get("origin"));
    }

    private static Map<String, Object> bootstrap(EtlHttpPolicy policy, Map<String, Object> frozen) {
        return policy.bootstrap((String) frozen.get("url"), (String) frozen.get("origin"),
                (String) frozen.get("policyId"), (String) frozen.get("policyHash"));
    }

    private static void assertFailure(String code, int status, Executable operation) {
        EtlFlowException failure = assertThrows(EtlFlowException.class, operation);
        assertEquals(code, failure.getCode());
        assertEquals(status, failure.getStatus());
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
    }

    private static String repeat(char value, int count) {
        char[] characters = new char[count];
        Arrays.fill(characters, value);
        return new String(characters);
    }

    private static String configuredOrigins(int count) {
        StringBuilder origins = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) origins.append(',');
            origins.append("https://host").append(i).append(".example");
        }
        return origins.toString();
    }
}
