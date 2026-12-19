package com.sqlmanager.etl.connector.http;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.routing.HttpRoutePlanner;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** A single GET, using only the first address already authorized by the endpoint policy. */
public final class PinnedHttpTransport implements AutoCloseable {
    private final HttpGet request;
    private final CloseableHttpClient client;
    private final PoolingHttpClientConnectionManager connectionManager;
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean closeFailed = new AtomicBoolean();
    private final AtomicReference<CloseableHttpResponse> activeResponse = new AtomicReference<>();

    public PinnedHttpTransport(HttpEndpointPolicy.ValidatedTarget target, int timeoutMillis) {
        this(target, timeoutMillis, java.util.Map.of());
    }

    public PinnedHttpTransport(HttpEndpointPolicy.ValidatedTarget target, int timeoutMillis,
                               java.util.Map<String, String> extraHeaders) {
        if (target == null || timeoutMillis <= 0 || timeoutMillis > 10_000) {
            throw new IllegalArgumentException("HTTP_TRANSPORT_ARGUMENT");
        }
        PoolingHttpClientConnectionManager manager = null;
        CloseableHttpClient builtClient = null;
        HttpGet get;
        try {
            Timeout timeout = Timeout.ofMilliseconds(timeoutMillis);
            RequestConfig requestConfig = RequestConfig.custom()
                    .setConnectionRequestTimeout(timeout)
                    .setResponseTimeout(timeout)
                    .setAuthenticationEnabled(false)
                    .setRedirectsEnabled(false)
                    .setContentCompressionEnabled(false)
                    .setProtocolUpgradeEnabled(false)
                    .setHardCancellationEnabled(true)
                    .build();
            get = new HttpGet(target.uri());
            get.setConfig(requestConfig);
            get.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
            if (extraHeaders != null) {
                for (java.util.Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                    String name = entry.getKey();
                    String value = entry.getValue();
                    if (name == null || value == null || name.isBlank()
                            || name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0
                            || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                        throw new IllegalArgumentException("HTTP_TRANSPORT_ARGUMENT");
                    }
                    get.setHeader(name, value);
                }
            }
            manager = PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(pinnedResolver(target))
                    .setTlsSocketStrategy(ClientTlsStrategyBuilder.create()
                            .setSslContext(SSLContexts.createDefault())
                            .setHostVerificationPolicy(HostnameVerificationPolicy.BOTH)
                            .setHostnameVerifier(new DefaultHostnameVerifier())
                            .buildClassic())
                    .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(timeout).build())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                    .setDefaultTlsConfig(TlsConfig.custom().setHandshakeTimeout(timeout).build())
                    .setMaxConnTotal(1)
                    .setMaxConnPerRoute(1)
                    .build();
            builtClient = HttpClients.custom()
                    .setConnectionManager(manager)
                    .setRoutePlanner(directRoutePlanner(target))
                    .setDefaultRequestConfig(requestConfig)
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .disableContentCompression()
                    .disableCookieManagement()
                    .disableAuthCaching()
                    .disableDefaultUserAgent()
                    .build();
        } catch (RuntimeException ignored) {
            if (manager != null) {
                try { manager.close(CloseMode.IMMEDIATE); }
                catch (RuntimeException cleanupIgnored) { /* Never expose third-party exceptions. */ }
            }
            if (builtClient != null) {
                try { builtClient.close(CloseMode.IMMEDIATE); }
                catch (RuntimeException cleanupIgnored) { /* Attempt both independent cleanups. */ }
            }
            throw new IllegalStateException("HTTP_TRANSPORT_INITIALIZATION");
        }
        // No partially initialized resources are published to execute/close/cancel.
        this.request = get;
        this.client = builtClient;
        this.connectionManager = manager;
    }

    public Response execute() throws IOException {
        checkOpen();
        if (!attempted.compareAndSet(false, true)) throw new IOException("HTTP_TRANSPORT_STATE");
        checkOpen();
        try {
            // This streaming overload does not consume the entity on return.
            CloseableHttpResponse response = client.execute(request);
            activeResponse.set(response);
            // A cancel/close racing with publication cannot leave a late response unowned.
            checkOpen();
            InputStream input = response.getEntity() == null
                    ? InputStream.nullInputStream() : response.getEntity().getContent();
            if (input == null) throw new IOException("HTTP_RESPONSE_FAILED");
            checkOpen();
            return new TransportResponse(response, new SafeBody(input));
        } catch (IOException | RuntimeException problem) {
            throw ioFailure("HTTP_REQUEST_FAILED", problem);
        }
    }

    public void cancel() {
        cancelled.set(true);
        shutdown();
    }

    @Override
    public void close() throws IOException {
        shutdown();
        // Keep the outcome, not a mutable Throwable that callers could attach secrets to.
        if (closeFailed.get()) throw new IOException("HTTP_CLOSE_FAILED");
    }

    public interface Response extends AutoCloseable {
        int statusCode();
        List<String> headerValues(String name);
        InputStream body();
        @Override
        void close() throws IOException;
    }

    static DnsResolver pinnedResolver(HttpEndpointPolicy.ValidatedTarget target) {
        if (target == null || target.pinnedAddresses().isEmpty()) {
            throw new IllegalArgumentException("HTTP_TRANSPORT_ARGUMENT");
        }
        String host = target.host();
        InetAddress first = target.pinnedAddresses().get(0);
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String requestedHost) throws UnknownHostException {
                requireHost(requestedHost);
                // A fresh array, one IP only; no resolver, reverse lookup, retry or fallback.
                return new InetAddress[]{first};
            }

            @Override
            public String resolveCanonicalHostname(String requestedHost) throws UnknownHostException {
                requireHost(requestedHost);
                return host;
            }

            private void requireHost(String requestedHost) throws UnknownHostException {
                if (!host.equals(requestedHost)) throw new UnknownHostException("HTTP_DNS_TARGET");
            }
        };
    }

    static HttpRoutePlanner directRoutePlanner(HttpEndpointPolicy.ValidatedTarget target) {
        if (target == null) throw new IllegalArgumentException("HTTP_TRANSPORT_ARGUMENT");
        String scheme = target.secure() ? "https" : "http";
        return (host, context) -> {
            if (host == null || !scheme.equals(host.getSchemeName())
                    || !target.host().equals(host.getHostName()) || host.getAddress() != null) {
                throw new HttpException("HTTP_ORIGIN_MISMATCH");
            }
            int port = host.getPort() == -1 ? target.secure() ? 443 : 80 : host.getPort();
            if (port != target.port()) throw new HttpException("HTTP_ORIGIN_MISMATCH");
            return new HttpRoute(new HttpHost(scheme, host.getHostName(), port), (InetAddress) null, target.secure());
        };
    }

    private void checkOpen() throws IOException {
        if (cancelled.get()) throw new IOException("HTTP_CANCELLED");
        if (closed.get()) throw new IOException("HTTP_TRANSPORT_CLOSED");
    }

    private void requireOpen() {
        if (cancelled.get()) throw new IllegalStateException("HTTP_CANCELLED");
        if (closed.get()) throw new IllegalStateException("HTTP_TRANSPORT_CLOSED");
    }

    private String failureCode(String fallback, Exception problem) {
        if (cancelled.get()) return "HTTP_CANCELLED";
        if (closed.get()) return "HTTP_TRANSPORT_CLOSED";
        if (problem instanceof SocketTimeoutException) return "HTTP_TIMEOUT";
        if (problem instanceof InterruptedIOException) return "HTTP_INTERRUPTED";
        return fallback;
    }

    private IOException ioFailure(String fallback, Exception problem) {
        String code = failureCode(fallback, problem);
        shutdown();
        return new IOException(code);
    }

    private IllegalStateException responseFailure(RuntimeException problem) {
        String code = failureCode("HTTP_RESPONSE_FAILED", problem);
        shutdown();
        return new IllegalStateException(code);
    }

    private void shutdown() {
        closed.set(true);
        // No lock is held across execute/read/cleanup. A concurrent cancel never waits for EOF
        // or for another closer; these final per-instance resources support repeated hard close.
        try { request.cancel(); }
        catch (RuntimeException ignored) { closeFailed.set(true); }
        try { connectionManager.close(CloseMode.IMMEDIATE); }
        catch (RuntimeException ignored) { closeFailed.set(true); }
        try { client.close(CloseMode.IMMEDIATE); }
        catch (RuntimeException ignored) { closeFailed.set(true); }
        CloseableHttpResponse response = activeResponse.getAndSet(null);
        if (response != null) {
            try {
                // Sockets are already aborted. Detach the entity before closing the response
                // shell: it must not drain an unread/never-ending body. Unlike close(IMMEDIATE),
                // close() preserves checked cleanup failures, and now has no entity to drain.
                response.setEntity(null);
                response.close();
            } catch (IOException | RuntimeException ignored) {
                closeFailed.set(true);
            }
        }
    }

    private final class TransportResponse implements Response {
        private final CloseableHttpResponse response;
        private final InputStream input;

        private TransportResponse(CloseableHttpResponse response, InputStream input) {
            this.response = response;
            this.input = input;
        }

        @Override
        public int statusCode() {
            requireOpen();
            try {
                int code = response.getCode();
                requireOpen();
                return code;
            } catch (RuntimeException problem) {
                throw responseFailure(problem);
            }
        }

        @Override
        public List<String> headerValues(String name) {
            requireOpen();
            if (name == null) throw new IllegalArgumentException("HTTP_HEADER_ARGUMENT");
            try {
                List<String> values = new ArrayList<>();
                for (Header header : response.getHeaders(name)) {
                    String value = header.getValue();
                    values.add(value == null ? "" : value);
                }
                requireOpen();
                return List.copyOf(values);
            } catch (RuntimeException problem) {
                throw responseFailure(problem);
            }
        }

        @Override
        public InputStream body() {
            requireOpen();
            return input;
        }

        @Override
        public void close() throws IOException {
            PinnedHttpTransport.this.close();
        }
    }

    private final class SafeBody extends InputStream {
        private final InputStream input;

        private SafeBody(InputStream input) {
            this.input = input;
        }

        @Override
        public int read() throws IOException {
            checkOpen();
            try {
                int value = input.read();
                checkOpen();
                return value;
            } catch (IOException | RuntimeException problem) {
                throw ioFailure("HTTP_BODY_FAILED", problem);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (buffer == null || offset < 0 || length < 0 || offset > buffer.length - length) {
                throw new IllegalArgumentException("HTTP_BODY_ARGUMENT");
            }
            checkOpen();
            if (length == 0) return 0;
            try {
                int count = input.read(buffer, offset, length);
                checkOpen();
                return count;
            } catch (IOException | RuntimeException problem) {
                throw ioFailure("HTTP_BODY_FAILED", problem);
            }
        }

        @Override
        public long skip(long count) throws IOException {
            checkOpen();
            if (count <= 0) return 0;
            try {
                long skipped = input.skip(count);
                checkOpen();
                return skipped;
            } catch (IOException | RuntimeException problem) {
                throw ioFailure("HTTP_BODY_FAILED", problem);
            }
        }

        @Override
        public int available() throws IOException {
            checkOpen();
            try {
                int available = input.available();
                checkOpen();
                return available;
            } catch (IOException | RuntimeException problem) {
                throw ioFailure("HTTP_BODY_FAILED", problem);
            }
        }

        @Override
        public void reset() throws IOException {
            checkOpen();
            throw new IOException("HTTP_BODY_RESET_UNSUPPORTED");
        }

        @Override
        public void close() throws IOException {
            // Never delegate to an entity stream whose close may read until EOF.
            PinnedHttpTransport.this.close();
        }
    }
}
