package com.sqlmanager.etl.connector.http;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.routing.HttpRoutePlanner;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Offline unit checks only: no socket, real DNS, server, trust-store or system-property changes. */
class PinnedHttpTransportTest {
    private static final String ORIGIN = "https://api.example.test";
    private static final String MARKER = "SYNTHETIC_PRIVATE_VALUE";

    @Test
    void resolverPinsOnlyTheFirstAddressAndKeepsOriginalNameWithoutAnotherLookup() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        HttpEndpointPolicy policy = new HttpEndpointPolicy(Set.of(ORIGIN), host -> {
            assertEquals("api.example.test", host);
            resolutions.incrementAndGet();
            return new InetAddress[]{publicAddress(8), publicAddress(1)};
        });
        HttpEndpointPolicy.ValidatedTarget target = policy.authorize(ORIGIN + "/items?cursor=a%2Fb");
        DnsResolver resolver = PinnedHttpTransport.pinnedResolver(target);
        assertEquals(2, target.pinnedAddresses().size());
        InetAddress[] first = resolver.resolve(target.host());
        assertEquals(1, first.length);
        assertArrayEquals(new byte[]{8, 8, 8, 8}, first[0].getAddress());
        assertEquals(target.host(), first[0].getHostName());
        assertEquals(target.host(), resolver.resolveCanonicalHostname(target.host()));
        first[0] = publicAddress(9);
        InetAddress[] second = resolver.resolve(target.host());
        assertNotSame(first, second);
        assertArrayEquals(new byte[]{8, 8, 8, 8}, second[0].getAddress());
        List<InetSocketAddress> sockets = resolver.resolve(target.host(), target.port());
        assertEquals(1, sockets.size());
        assertFalse(sockets.get(0).isUnresolved());
        assertEquals(target.host(), sockets.get(0).getHostString());
        assertEquals(443, sockets.get(0).getPort());
        assertEquals(1, resolutions.get());
    }

    @Test
    void bothResolverMethodsRejectEveryOtherNameWithoutFallback() throws Exception {
        DnsResolver resolver = PinnedHttpTransport.pinnedResolver(target());
        for (String host : new String[]{null, "", "API.EXAMPLE.TEST", "other.example.test",
                "api.example.test.", "8.8.8.8", "api.example.test.evil.test"}) {
            assertSafe("HTTP_DNS_TARGET", assertThrows(UnknownHostException.class, () -> resolver.resolve(host)));
            assertSafe("HTTP_DNS_TARGET", assertThrows(UnknownHostException.class,
                    () -> resolver.resolveCanonicalHostname(host)));
            assertSafe("HTTP_DNS_TARGET", assertThrows(UnknownHostException.class,
                    () -> resolver.resolve(host, 443)));
        }
    }

    @Test
    void directRoutesPreserveTheTargetAndIgnoreProxyContext() throws Exception {
        for (String origin : List.of(ORIGIN, "http://api.example.test", "https://api.example.test:8443",
                "http://api.example.test:8080", "https://[2606:4700:4700::1111]:8443")) {
            HttpEndpointPolicy.ValidatedTarget target = target(origin);
            HttpClientContext context = HttpClientContext.create();
            context.setRequestConfig(RequestConfig.custom()
                    .setProxy(new HttpHost("http", "proxy.example.test", 8888)).build());
            HttpHost host = new HttpHost(target.secure() ? "https" : "http", target.host(), target.port());
            HttpRoute route = PinnedHttpTransport.directRoutePlanner(target).determineRoute(host, context);
            assertEquals(host, route.getTargetHost());
            assertEquals(target.host(), route.getTargetHost().getHostName());
            assertEquals(target.secure(), route.isSecure());
            assertEquals(1, route.getHopCount());
            assertNull(route.getProxyHost());
            assertNull(route.getLocalAddress());
            assertNull(route.getUnixDomainSocket());
            assertFalse(route.isTunnelled());
        }
        for (String origin : List.of(ORIGIN, "http://api.example.test")) {
            HttpEndpointPolicy.ValidatedTarget target = target(origin);
            HttpHost implicitPort = new HttpHost(target.secure() ? "https" : "http", target.host(), -1);
            HttpRoute route = PinnedHttpTransport.directRoutePlanner(target).determineRoute(implicitPort, null);
            assertEquals(target.host(), route.getTargetHost().getHostName());
            assertEquals(target.port(), route.getTargetHost().getPort());
            assertNull(route.getProxyHost());
        }
    }

    @Test
    void routePlannerRejectsWrongOriginsAndPreboundAddresses() throws Exception {
        HttpRoutePlanner planner = PinnedHttpTransport.directRoutePlanner(target());
        for (HttpHost host : new HttpHost[]{null,
                new HttpHost("http", "api.example.test", 443),
                new HttpHost("https", "api.example.test", 8443),
                new HttpHost("https", "other.example.test", 443),
                new HttpHost("https", "api.example.test.evil.test", 443),
                new HttpHost("https", publicAddress(1), "api.example.test", 443)}) {
            assertSafe("HTTP_ORIGIN_MISMATCH", assertThrows(HttpException.class,
                    () -> planner.determineRoute(host, null)));
        }
        HttpRoutePlanner nonDefault = PinnedHttpTransport.directRoutePlanner(target("https://api.example.test:8443"));
        assertSafe("HTTP_ORIGIN_MISMATCH", assertThrows(HttpException.class,
                () -> nonDefault.determineRoute(new HttpHost("https", "api.example.test", -1), null)));
    }

    @Test
    void rejectsInvalidArgumentsBeforeCreatingAnyRequestResources() throws Exception {
        HttpEndpointPolicy.ValidatedTarget target = target();
        for (int timeout : new int[]{Integer.MIN_VALUE, -1, 0, 10_001, Integer.MAX_VALUE}) {
            assertSafe("HTTP_TRANSPORT_ARGUMENT", assertThrows(IllegalArgumentException.class,
                    () -> new PinnedHttpTransport(target, timeout)));
        }
        assertSafe("HTTP_TRANSPORT_ARGUMENT", assertThrows(IllegalArgumentException.class,
                () -> new PinnedHttpTransport(null, 1)));
        assertSafe("HTTP_TRANSPORT_ARGUMENT", assertThrows(IllegalArgumentException.class,
                () -> PinnedHttpTransport.pinnedResolver(null)));
        assertSafe("HTTP_TRANSPORT_ARGUMENT", assertThrows(IllegalArgumentException.class,
                () -> PinnedHttpTransport.directRoutePlanner(null)));
    }

    @Test
    void createsPrivateSingleConnectionClientsAndAnUnmodifiedIdentityOnlyGet() throws Exception {
        HttpEndpointPolicy.ValidatedTarget target = new HttpEndpointPolicy(Set.of(ORIGIN),
                host -> new InetAddress[]{publicAddress(8)}).authorize(ORIGIN + "/items?cursor=a%2Fb%2Bc");
        try (PinnedHttpTransport first = new PinnedHttpTransport(target, 1234);
             PinnedHttpTransport second = new PinnedHttpTransport(target, 1)) {
            HttpGet request = field(first, "request", HttpGet.class);
            assertEquals("GET", request.getMethod());
            assertEquals(target.uri(), request.getUri());
            assertEquals("/items?cursor=a%2Fb%2Bc", request.getRequestUri());
            assertNull(request.getEntity());
            assertEquals(1, request.getHeaders().length);
            assertEquals("identity", request.getFirstHeader("Accept-Encoding").getValue());
            assertNull(request.getFirstHeader("Authorization"));
            assertNull(request.getFirstHeader("Proxy-Authorization"));
            assertNull(request.getFirstHeader("Cookie"));
            RequestConfig config = request.getConfig();
            assertEquals(1234, config.getConnectionRequestTimeout().toMilliseconds());
            assertEquals(1234, config.getResponseTimeout().toMilliseconds());
            assertTrue(config.isHardCancellationEnabled());
            assertFalse(config.isAuthenticationEnabled());
            assertFalse(config.isRedirectsEnabled());
            assertFalse(config.isContentCompressionEnabled());
            assertFalse(config.isProtocolUpgradeEnabled());
            PoolingHttpClientConnectionManager pool = field(first, "connectionManager", PoolingHttpClientConnectionManager.class);
            assertEquals(1, pool.getMaxTotal());
            assertEquals(1, pool.getDefaultMaxPerRoute());
            // The deprecated getter always returns DEFAULT in 5.6.5; inspect the actual route resolver.
            var resolveSocket = PoolingHttpClientConnectionManager.class
                    .getDeclaredMethod("resolveSocketConfig", HttpRoute.class);
            resolveSocket.setAccessible(true);
            var socketConfig = (org.apache.hc.core5.http.io.SocketConfig) resolveSocket.invoke(pool,
                    PinnedHttpTransport.directRoutePlanner(target).determineRoute(
                            new HttpHost("https", target.host(), target.port()), null));
            assertEquals(1234, socketConfig.getSoTimeout().toMilliseconds());
            assertNotSame(pool, field(second, "connectionManager", PoolingHttpClientConnectionManager.class));
            assertNotSame(field(first, "client", CloseableHttpClient.class), field(second, "client", CloseableHttpClient.class));
        }
    }

    @Test
    void closedCancelledAndAlreadyAttemptedInstancesRejectExecutionBeforeIo() throws Exception {
        PinnedHttpTransport closed = new PinnedHttpTransport(target(), 10_000);
        closed.close();
        closed.close();
        assertTrue(field(closed, "request", HttpGet.class).isCancelled());
        assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IOException.class, closed::execute));
        try (PinnedHttpTransport cancelled = new PinnedHttpTransport(target(), 1)) {
            cancelled.cancel();
            cancelled.cancel();
            assertTrue(field(cancelled, "request", HttpGet.class).isCancelled());
            assertSafe("HTTP_CANCELLED", assertThrows(IOException.class, cancelled::execute));
        }
        try (PinnedHttpTransport attempted = new PinnedHttpTransport(target(), 1)) {
            // Set only the local gate; never perform a first request even against a synthetic IP.
            field(attempted, "attempted", AtomicBoolean.class).set(true);
            assertSafe("HTTP_TRANSPORT_STATE", assertThrows(IOException.class, attempted::execute));
        }
    }

    @Test
    void responseAndBodyStayLazyAndAreInvalidatedTogether() throws Exception {
        try (PinnedHttpTransport transport = new PinnedHttpTransport(target(), 1)) {
            AtomicInteger reads = new AtomicInteger();
            InputStream source = new ByteArrayInputStream(new byte[]{1, 2, 3}) {
                @Override
                public synchronized int read() {
                    reads.incrementAndGet();
                    return super.read();
                }
            };
            BasicClassicHttpResponse raw = new BasicClassicHttpResponse(206);
            raw.addHeader("X-Value", "one");
            raw.addHeader("x-value", "two");
            CloseableHttpResponse adapted = CloseableHttpResponse.adapt(raw);
            attachResponse(transport, adapted);
            InputStream body = safeBody(transport, source);
            PinnedHttpTransport.Response response = response(transport, adapted, body);
            assertEquals(0, reads.get());
            assertEquals(206, response.statusCode());
            assertEquals(List.of("one", "two"), response.headerValues("X-VALUE"));
            assertEquals(List.of(), response.headerValues("Missing"));
            assertThrows(UnsupportedOperationException.class, () -> response.headerValues("X-Value").clear());
            assertSame(body, response.body());
            assertEquals(1, body.read());
            assertSafe("HTTP_BODY_RESET_UNSUPPORTED", assertThrows(IOException.class, body::reset));
            body.close();
            response.close();
            assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IllegalStateException.class, response::statusCode));
            assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IllegalStateException.class, () -> response.headerValues("X-Value")));
            assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IllegalStateException.class, response::body));
            assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IOException.class, body::read));
            assertEquals(1, reads.get());
        }
    }

    @Test
    void bodyFailuresDiscardOriginalCausesAndSuppressedData() throws Exception {
        Exception[] problems = {new IOException(MARKER), new IllegalStateException(MARKER),
                new SocketTimeoutException(MARKER), new InterruptedIOException(MARKER)};
        String[] codes = {"HTTP_BODY_FAILED", "HTTP_BODY_FAILED", "HTTP_TIMEOUT", "HTTP_INTERRUPTED"};
        for (int i = 0; i < problems.length; i++) {
            Exception problem = problems[i];
            problem.addSuppressed(new IOException(MARKER));
            try (PinnedHttpTransport transport = new PinnedHttpTransport(target(), 1)) {
                InputStream body = safeBody(transport, new InputStream() {
                    @Override
                    public int read() throws IOException {
                        if (problem instanceof IOException io) throw io;
                        throw (RuntimeException) problem;
                    }
                });
                assertSafe(codes[i], assertThrows(IOException.class, body::read));
                assertSafe("HTTP_TRANSPORT_CLOSED", assertThrows(IOException.class, transport::execute));
            }
        }
    }

    @Test
    void closesWithoutDrainingAndRetainsFailureAcrossEveryLaterClose() throws Exception {
        PinnedHttpTransport transport = new PinnedHttpTransport(target(), 1);
        AtomicInteger closes = new AtomicInteger();
        BasicClassicHttpResponse raw = new BasicClassicHttpResponse(200) {
            @Override
            public void close() throws IOException {
                closes.incrementAndGet();
                assertNull(getEntity(), "The unread entity must be detached before shell close");
                IOException problem = new IOException(MARKER, new IllegalStateException(MARKER));
                problem.addSuppressed(new IOException(MARKER));
                throw problem;
            }
        };
        raw.setEntity(new InputStreamEntity(new InputStream() {
            @Override
            public int read() {
                fail("Close/cancel must not drain the unread body");
                return -1;
            }
            @Override
            public void close() {
                fail("Close/cancel must not invoke a draining entity close");
            }
        }, ContentType.APPLICATION_OCTET_STREAM));
        attachResponse(transport, CloseableHttpResponse.adapt(raw));
        IOException first = assertThrows(IOException.class, transport::close);
        assertSafe("HTTP_CLOSE_FAILED", first);
        IOException second = assertThrows(IOException.class, transport::close);
        assertSafe("HTTP_CLOSE_FAILED", second);
        assertNotSame(first, second);
        assertDoesNotThrow(transport::cancel);
        assertSafe("HTTP_CLOSE_FAILED", assertThrows(IOException.class, transport::close));
        assertEquals(1, closes.get());
        assertTrue(field(transport, "connectionManager", PoolingHttpClientConnectionManager.class).isClosed());
    }

    @Test
    @Timeout(5)
    void cancellationDoesNotWaitForTheBodyReadersLockOrEof() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (PinnedHttpTransport transport = new PinnedHttpTransport(target(), 1)) {
            InputStream body = safeBody(transport, new InputStream() {
                @Override
                public synchronized int read() throws IOException {
                    reading.countDown();
                    try {
                        if (!aborted.await(2, TimeUnit.SECONDS)) throw new IOException(MARKER);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        throw new IOException(MARKER);
                    }
                    throw new IOException(MARKER);
                }
            });
            BasicClassicHttpResponse raw = new BasicClassicHttpResponse(200) {
                @Override
                public void close() {
                    assertNull(getEntity());
                    aborted.countDown();
                }
            };
            attachResponse(transport, CloseableHttpResponse.adapt(raw));
            Future<IOException> result = executor.submit(() -> assertThrows(IOException.class, body::read));
            assertTrue(reading.await(1, TimeUnit.SECONDS));
            transport.cancel();
            assertSafe("HTTP_CANCELLED", result.get(1, TimeUnit.SECONDS));
            assertEquals(0, aborted.getCount());
        } finally {
            aborted.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(1, TimeUnit.SECONDS));
        }
    }

    private static HttpEndpointPolicy.ValidatedTarget target() {
        return target(ORIGIN);
    }

    private static HttpEndpointPolicy.ValidatedTarget target(String origin) {
        return new HttpEndpointPolicy(Set.of(origin), host -> new InetAddress[]{publicAddress(8), publicAddress(1)})
                .authorize(origin + "/items?cursor=a%2Fb");
    }

    private static InetAddress publicAddress(int octet) throws UnknownHostException {
        return InetAddress.getByAddress("synthetic-resolver-name.example.test",
                new byte[]{(byte) octet, (byte) octet, (byte) octet, (byte) octet});
    }

    private static void assertSafe(String code, Throwable problem) {
        assertEquals(code, problem.getMessage());
        assertNull(problem.getCause());
        assertEquals(0, problem.getSuppressed().length);
        assertFalse(problem.toString().contains(MARKER));
    }

    private static <T> T field(PinnedHttpTransport transport, String name, Class<T> type)
            throws ReflectiveOperationException {
        Field field = PinnedHttpTransport.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(transport));
    }

    // Reflection is confined to offline test doubles; production exposes no client/response
    // injection path and every transport still constructs its own real, never-connected client.
    @SuppressWarnings("unchecked")
    private static void attachResponse(PinnedHttpTransport transport, CloseableHttpResponse response)
            throws ReflectiveOperationException {
        AtomicReference<CloseableHttpResponse> slot =
                (AtomicReference<CloseableHttpResponse>) field(transport, "activeResponse", AtomicReference.class);
        assertTrue(slot.compareAndSet(null, response));
    }

    private static InputStream safeBody(PinnedHttpTransport transport, InputStream input)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName(PinnedHttpTransport.class.getName() + "$SafeBody");
        Constructor<?> constructor = type.getDeclaredConstructor(PinnedHttpTransport.class, InputStream.class);
        constructor.setAccessible(true);
        return (InputStream) constructor.newInstance(transport, input);
    }

    private static PinnedHttpTransport.Response response(PinnedHttpTransport transport,
                                                        CloseableHttpResponse raw, InputStream body)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName(PinnedHttpTransport.class.getName() + "$TransportResponse");
        Constructor<?> constructor = type.getDeclaredConstructor(PinnedHttpTransport.class,
                CloseableHttpResponse.class, InputStream.class);
        constructor.setAccessible(true);
        return (PinnedHttpTransport.Response) constructor.newInstance(transport, raw, body);
    }
}
