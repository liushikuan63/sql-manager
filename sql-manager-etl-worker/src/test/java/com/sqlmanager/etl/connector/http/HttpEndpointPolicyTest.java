package com.sqlmanager.etl.connector.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sqlmanager.etl.connector.http.HttpEndpointPolicy.Code.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpEndpointPolicyTest {
    private static final String ORIGIN = "https://api.example.test";

    @Test
    void pinsEveryValidatedAddressWithoutMutatingHostTlsIdentityOrRawQuery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        InetAddress[] resolved = {ip("8.8.8.8"), ip("2606:4700:4700::1111"), ip("8.8.8.8")};
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            assertEquals("api.example.test", host);
            calls.incrementAndGet();
            return resolved;
        });
        HttpEndpointPolicy.ValidatedTarget target = policy.authorize("HTTPS://API.EXAMPLE.TEST:443/v1/items?cursor=a%2Fb%2Bc");
        assertEquals("https://api.example.test/v1/items?cursor=a%2Fb%2Bc", target.uri().toASCIIString());
        assertEquals("api.example.test", target.host());
        assertEquals(443, target.port());
        assertTrue(target.secure());
        assertEquals(1, calls.get());
        assertEquals(2, target.pinnedAddresses().size());
        resolved[0] = ip("127.0.0.1");
        assertEquals("8.8.8.8", target.pinnedAddresses().get(0).getHostAddress());
        byte[] copy = target.pinnedAddresses().get(0).getAddress();
        copy[0] = 127;
        assertEquals(8, target.pinnedAddresses().get(0).getAddress()[0]);
        assertThrows(UnsupportedOperationException.class, () -> target.pinnedAddresses().clear());
    }

    @Test
    void authorizesExactConfiguredSchemeHostAndPortBeforeDns() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            calls.incrementAndGet();
            return new InetAddress[]{ip("8.8.8.8")};
        });
        for (String request : List.of("http://api.example.test/data", "https://api.example.test:8443/data",
                "https://api.example.test.evil.test/data", "https://other.example.test/data")) {
            assertCode(ORIGIN_NOT_ALLOWED, () -> policy.authorize(request));
        }
        assertEquals(0, calls.get());
        assertNotNull(policy.authorize(ORIGIN));
        assertEquals(1, calls.get());
    }

    @Test
    void supportsExplicitNonDefaultPortsAndExplicitHttpOrigins() throws Exception {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of("http://api.example.test:8080"),
                host -> new InetAddress[]{ip("1.1.1.1")});
        HttpEndpointPolicy.ValidatedTarget target = policy.authorize("http://api.example.test:8080/data");
        assertEquals(8080, target.port());
        assertFalse(target.secure());
        assertCode(ORIGIN_NOT_ALLOWED, () -> policy.authorize("http://api.example.test/data"));
        assertCode(ORIGIN_NOT_ALLOWED, () -> policy.authorize("https://api.example.test:8080/data"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://name:password@api.example.test/data", "https://@api.example.test/data",
            "https://api.example.test/data#fragment", "https://api.example.test/data#",
            "file:///etc/passwd", "ftp://api.example.test/data", "gopher://api.example.test/data",
            "//api.example.test/data", "https:api.example.test/data", "https:///api.example.test/data",
            "https://api.example.test:0/data", "https://api.example.test:65536/data",
            "https://api.example.test:0443/data", "https://api.example.test:/data",
            "https://api.example.test:+443/data", "https://api.example.test%2Fevil.test/data",
            "https://api.example.test%00.evil.test/data", "https://api.example.test./data",
            "https://localhost/data", "https://api..example.test/data", "https://-api.example.test/data",
            "https://api-.example.test/data", "https://例子.example/data",
            "https://127.1/data", "https://2130706433/data", "https://0177.0.0.1/data",
            "https://0x7f000001/data", "https://0x7f.0x0.0x0.0x1/data",
            "https://256.0.0.1/data", "https://[fe80::1%25eth0]/data",
            "https://[::ffff:127.0.0.1]/data", "https://api.example.test/\nprivate"
    })
    void rejectsAmbiguousAndNonHttpUrlsWithoutDns(String request) {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            fail("Ambiguous URL must not reach DNS");
            return null;
        });
        HttpEndpointPolicy.PolicyException failure = assertThrows(HttpEndpointPolicy.PolicyException.class,
                () -> policy.authorize(request));
        assertTrue(failure.code() == INVALID_URL || failure.code() == ADDRESS_NOT_PUBLIC);
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0.0.0.0", "0.255.255.255", "10.0.0.0", "10.255.255.255",
            "100.64.0.0", "100.127.255.255", "127.0.0.0", "127.255.255.255",
            "169.254.0.0", "169.254.255.255", "172.16.0.0", "172.31.255.255",
            "192.0.0.0", "192.0.0.255", "192.0.2.0", "192.0.2.255",
            "192.31.196.0", "192.31.196.255", "192.52.193.0", "192.52.193.255",
            "192.88.99.0", "192.88.99.255", "192.168.0.0", "192.168.255.255",
            "192.175.48.0", "192.175.48.255", "198.18.0.0", "198.19.255.255",
            "198.51.100.0", "198.51.100.255", "203.0.113.0", "203.0.113.255",
            "224.0.0.0", "239.255.255.255", "240.0.0.0", "255.255.255.255",
            "168.63.129.16", "::", "::1", "::ffff:127.0.0.1", "64:ff9b::7f00:1",
            "64:ff9b:1::1", "100::1", "100:0:0:1::1", "2001::1", "2001:1ff:ffff::1",
            "2001:db8::1", "2002:0808:0808::1", "2620:4f:8000::1", "3ffe::1",
            "3fff::1", "3fff:fff:ffff::1", "5f00::1", "fc00::1", "fdff::1",
            "fe80::1", "febf::1", "ff02::1", "1000::1", "4000::1"
    })
    void rejectsSpecialUseAndNonGlobalIpv4AndIpv6Answers(String address) throws Exception {
        InetAddress literal = ip(address);
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{literal});
        assertCode(ADDRESS_NOT_PUBLIC, () -> policy.authorize(ORIGIN + "/data"));
        assertFalse(HttpEndpointPolicy.isPublicAddress(literal.getAddress()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1.0.0.0", "8.8.8.8", "9.255.255.255", "11.0.0.0", "100.63.255.255",
            "100.128.0.0", "126.255.255.255", "128.0.0.0", "169.253.255.255", "169.255.0.0",
            "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "198.17.255.255",
            "198.20.0.0", "223.255.255.255", "168.63.129.15", "168.63.129.17",
            "2001:200::1", "2001:4860:4860::8888", "2606:4700:4700::1111", "3ffd::1", "3fff:1000::1"
    })
    void acceptsNormalUnicastBoundariesWithoutBroadeningDeniedRanges(String address) throws Exception {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{ip(address)});
        assertEquals(1, policy.authorize(ORIGIN + "/data").pinnedAddresses().size());
        assertTrue(HttpEndpointPolicy.isPublicAddress(ip(address).getAddress()));
    }

    @Test
    void rejectsAllAnswersWhenOnlyOneAddressIsPrivate() throws Exception {
        for (InetAddress[] addresses : List.of(
                new InetAddress[]{ip("8.8.8.8"), ip("127.0.0.1")},
                new InetAddress[]{ip("::1"), ip("2606:4700:4700::1111")})) {
            HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> addresses);
            assertCode(ADDRESS_NOT_PUBLIC, () -> policy.authorize(ORIGIN + "/data"));
        }
    }

    @Test
    void rechecksResolutionForEveryRequestAndRejectsDnsRebinding() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host ->
                new InetAddress[]{ip(calls.incrementAndGet() == 1 ? "8.8.8.8" : "169.254.169.254")});
        assertNotNull(policy.authorize(ORIGIN + "/page/1"));
        assertCode(ADDRESS_NOT_PUBLIC, () -> policy.authorize(ORIGIN + "/page/2"));
        assertEquals(2, calls.get());
    }

    @Test
    void doesNotResolveNumericLiteralOriginsOrDiscardIpv6Identity() {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(
                Set.of("https://8.8.8.8", "https://[2606:4700:4700::1111]:8443"), host -> {
            fail("IP literals must not be resolved as host names");
            return null;
        });
        HttpEndpointPolicy.ValidatedTarget v4 = policy.authorize("https://8.8.8.8/items");
        assertEquals("8.8.8.8", v4.host());
        assertEquals("8.8.8.8", v4.pinnedAddresses().get(0).getHostAddress());
        HttpEndpointPolicy.ValidatedTarget v6 = policy.authorize("https://[2606:4700:4700:0:0:0:0:1111]:8443/items");
        assertEquals(8443, v6.port());
        assertEquals("2606:4700:4700:0:0:0:0:1111", v6.host());
        assertEquals("https://[2606:4700:4700:0:0:0:0:1111]:8443/items", v6.uri().toASCIIString());
    }

    @Test
    void rejectsPrivateLiteralOriginsEvenWhenExplicitlyConfigured() {
        for (String origin : List.of("http://127.0.0.1", "http://169.254.169.254", "https://[::1]",
                "https://[fc00::1]", "https://192.0.0.9")) {
            assertCode(ADDRESS_NOT_PUBLIC, () -> new HttpEndpointPolicy(Set.of(origin), host -> null));
        }
    }

    @Test
    void requiresNonEmptyBoundedOriginConfigurationWithoutPathsCredentialsOrQuery() {
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(Set.of(), host -> null));
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(null, host -> null));
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(Set.of(ORIGIN), null));
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(Set.of(ORIGIN + "/private"), host -> null));
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(Set.of(ORIGIN + "?token=x"), host -> null));
        Set<String> excessive = new HashSet<>();
        for (int i = 0; i <= HttpEndpointPolicy.MAX_ORIGINS; i++) excessive.add("https://api" + i + ".example.test");
        assertCode(INVALID_CONFIGURATION, () -> new HttpEndpointPolicy(excessive, host -> null));
    }

    @Test
    void rejectsEmptyNullOversizedAndMalformedDnsResultsWithSafeCodes() throws Exception {
        for (InetAddress[] result : new InetAddress[][]{null, new InetAddress[0], new InetAddress[]{null}}) {
            HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> result);
            assertCode(DNS_FAILED, () -> policy.authorize(ORIGIN));
        }
        InetAddress[] excessive = new InetAddress[HttpEndpointPolicy.MAX_RESOLVED_ADDRESSES + 1];
        java.util.Arrays.fill(excessive, ip("8.8.8.8"));
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> excessive);
        assertCode(DNS_RESULT_LIMIT, () -> policy.authorize(ORIGIN));
        assertFalse(HttpEndpointPolicy.isPublicAddress(null));
        assertFalse(HttpEndpointPolicy.isPublicAddress(new byte[5]));
    }

    @Test
    void neverPropagatesCredentialsQueryDataOrResolverCause() {
        String marker = "SYNTHETIC_SECRET_MUST_NOT_ESCAPE";
        for (boolean checked : List.of(true, false)) {
            HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
                if (checked) throw new UnknownHostException(marker);
                throw new IllegalStateException(marker);
            });
            HttpEndpointPolicy.PolicyException failure = assertThrows(HttpEndpointPolicy.PolicyException.class,
                    () -> policy.authorize(ORIGIN + "/data?api_key=" + marker));
            assertEquals(DNS_FAILED, failure.code());
            assertEquals("DNS_FAILED", failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @Test
    void rejectsNonzeroIpv6ScopeRatherThanLosingScopeDuringPinning() throws Exception {
        InetAddress address = java.net.Inet6Address.getByAddress(null, ip("2606:4700:4700::1111").getAddress(), 2);
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{address});
        assertCode(DNS_FAILED, () -> policy.authorize(ORIGIN));
    }

    @Test
    void enforcesUrlLengthBeforeDnsAndAfterAsciiEncoding() throws Exception {
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> new InetAddress[]{ip("8.8.8.8")});
        String exact = ORIGIN + "/" + "a".repeat(HttpEndpointPolicy.MAX_URL_LENGTH - ORIGIN.length() - 1);
        assertEquals(HttpEndpointPolicy.MAX_URL_LENGTH, policy.authorize(exact).uri().toASCIIString().length());
        assertCode(INVALID_URL, () -> policy.authorize(exact + "a"));
        assertCode(INVALID_URL, () -> policy.authorize(ORIGIN + "/" + "中".repeat(1000)));
        assertCode(INVALID_URL, () -> policy.authorize(null));
        assertCode(INVALID_URL, () -> policy.authorize(""));
    }

    private static InetAddress ip(String value) throws UnknownHostException {
        return InetAddress.getByName(value);
    }

    private static void assertCode(HttpEndpointPolicy.Code code, org.junit.jupiter.api.function.Executable action) {
        HttpEndpointPolicy.PolicyException failure = assertThrows(HttpEndpointPolicy.PolicyException.class, action);
        assertEquals(code, failure.code());
        assertEquals(code.name(), failure.getMessage());
        assertNull(failure.getCause());
    }
}
