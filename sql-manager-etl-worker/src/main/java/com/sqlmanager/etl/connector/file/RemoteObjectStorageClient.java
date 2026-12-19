package com.sqlmanager.etl.connector.file;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * P7 Remote Object Storage client abstraction supporting LOCAL, HTTP/HTTPS (S3/OSS/MinIO presigned or endpoint URLs),
 * and URI parsing for s3://, oss://, minio://, and sftp:// storage targets.
 */
public final class RemoteObjectStorageClient {

    public enum Scheme {
        LOCAL,
        S3,
        OSS,
        MINIO,
        SFTP,
        HTTP,
        HTTPS
    }

    public record StorageLocation(Scheme scheme, String bucketOrHost, String objectKey, String rawUri) {
    }

    /** R8-B9 AWS SigV4 credentials for S3 / MinIO / OSS S3-compatible endpoints. */
    public record S3Credentials(String endpointUrl, String region, String accessKey, String secretKey) {
        public S3Credentials {
            if (endpointUrl == null || endpointUrl.isBlank()) throw new IllegalArgumentException("endpointUrl is required");
            if (region == null || region.isBlank()) throw new IllegalArgumentException("region is required");
            if (accessKey == null || accessKey.isBlank()) throw new IllegalArgumentException("accessKey is required");
            if (secretKey == null || secretKey.isBlank()) throw new IllegalArgumentException("secretKey is required");
        }
    }

    private RemoteObjectStorageClient() {
    }

    public static StorageLocation parseUri(String rawUri) {
        if (rawUri == null || rawUri.trim().isEmpty()) {
            throw new IllegalArgumentException("Storage URI must not be blank");
        }
        String trimmed = rawUri.trim();
        if (!trimmed.contains("://")) {
            return new StorageLocation(Scheme.LOCAL, "", trimmed, trimmed);
        }
        URI uri = URI.create(trimmed);
        String schemeStr = uri.getScheme() == null ? "local" : uri.getScheme().toLowerCase(Locale.ROOT);
        Scheme scheme = switch (schemeStr) {
            case "s3" -> Scheme.S3;
            case "oss" -> Scheme.OSS;
            case "minio" -> Scheme.MINIO;
            case "sftp" -> Scheme.SFTP;
            case "http" -> Scheme.HTTP;
            case "https" -> Scheme.HTTPS;
            case "file" -> Scheme.LOCAL;
            default -> throw new IllegalArgumentException("Unsupported storage scheme: " + schemeStr);
        };
        String host = uri.getHost() == null ? "" : uri.getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (path.startsWith("/") && scheme != Scheme.LOCAL) {
            path = path.substring(1);
        }
        return new StorageLocation(scheme, host, path, trimmed);
    }

    /**
     * Uploads bytes to an HTTP/HTTPS object storage endpoint (S3/OSS/MinIO presigned URL or gateway)
     * or writes directly to local path when scheme is LOCAL.
     */
    public static void putObject(String uriOrEndpoint, byte[] content, String contentType, String authHeader) throws IOException {
        putObject(uriOrEndpoint, content, contentType, authHeader, 30_000);
    }

    public static void putObject(String uriOrEndpoint, byte[] content, String contentType, String authHeader, int timeoutMs) throws IOException {
        StorageLocation loc = parseUri(uriOrEndpoint);
        if (loc.scheme() == Scheme.LOCAL) {
            Path target = Path.of(loc.objectKey());
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.write(target, content);
            return;
        }
        if (loc.scheme() == Scheme.HTTP || loc.scheme() == Scheme.HTTPS) {
            validateHttpEndpoint(uriOrEndpoint);
            HttpURLConnection conn = (HttpURLConnection) new URL(uriOrEndpoint).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("PUT");
            int effectiveTimeoutMs = Math.max(1000, timeoutMs);
            conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
            conn.setReadTimeout(effectiveTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType == null ? "application/octet-stream" : contentType);
            if (authHeader != null && !authHeader.isEmpty()) {
                conn.setRequestProperty("Authorization", authHeader);
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(content);
            }
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code < 200 || code >= 300) {
                throw new IOException("PUT object failed with HTTP " + code);
            }
            return;
        }
        throw new IllegalStateException("Direct network transfer for scheme " + loc.scheme()
                + " requires resolved HTTP/HTTPS endpoint or gateway URL");
    }

    /**
     * Downloads bytes from an HTTP/HTTPS object storage endpoint or reads from local path.
     */
    public static byte[] getObject(String uriOrEndpoint, String authHeader) throws IOException {
        return getObject(uriOrEndpoint, authHeader, 30_000);
    }

    public static byte[] getObject(String uriOrEndpoint, String authHeader, int timeoutMs) throws IOException {
        StorageLocation loc = parseUri(uriOrEndpoint);
        if (loc.scheme() == Scheme.LOCAL) {
            return Files.readAllBytes(Path.of(loc.objectKey()));
        }
        if (loc.scheme() == Scheme.HTTP || loc.scheme() == Scheme.HTTPS) {
            validateHttpEndpoint(uriOrEndpoint);
            HttpURLConnection conn = (HttpURLConnection) new URL(uriOrEndpoint).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            int effectiveTimeoutMs = Math.max(1000, timeoutMs);
            conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
            conn.setReadTimeout(effectiveTimeoutMs);
            if (authHeader != null && !authHeader.isEmpty()) {
                conn.setRequestProperty("Authorization", authHeader);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("GET object failed with HTTP " + code);
            }
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            } finally {
                conn.disconnect();
            }
        }
        throw new IllegalStateException("Direct network transfer for scheme " + loc.scheme()
                + " requires resolved HTTP/HTTPS endpoint or gateway URL");
    }

    /**
     * R8-B9 (REQ-R8-13): Signs and executes an S3/MinIO/OSS HTTP PUT using {@link S3SigV4Signer}.
     * Rejects 3xx redirects and private/loopback SSRF endpoints.
     */
    public static void putS3Object(String s3Uri, S3Credentials creds, byte[] content, String contentType,
                                   int timeoutMs) throws IOException {
        putS3ObjectInternal(s3Uri, creds, content, contentType, timeoutMs, java.time.Instant.now(), false);
    }

    /**
     * R8-B9 (REQ-R8-13): Signs and executes an S3/MinIO/OSS HTTP GET using {@link S3SigV4Signer}.
     * Rejects 3xx redirects and private/loopback SSRF endpoints.
     */
    public static byte[] getS3Object(String s3Uri, S3Credentials creds, int timeoutMs) throws IOException {
        return getS3ObjectInternal(s3Uri, creds, timeoutMs, java.time.Instant.now(), false);
    }

    static void putS3ObjectInternal(String s3Uri, S3Credentials creds, byte[] content, String contentType,
                                    int timeoutMs, java.time.Instant timestamp, boolean allowLoopbackForTest) throws IOException {
        java.util.Objects.requireNonNull(creds, "creds");
        String resolvedUrl = resolveS3Url(s3Uri, creds.endpointUrl());
        if (!allowLoopbackForTest) {
            validateHttpEndpoint(resolvedUrl);
        }
        URI uri = URI.create(resolvedUrl);
        String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
        String canonicalUri = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        String canonicalQuery = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        byte[] payload = content == null ? new byte[0] : content;
        java.util.Map<String, String> signed = S3SigV4Signer.signHeaders(
                "PUT", host, canonicalUri, canonicalQuery,
                creds.region(), creds.accessKey(), creds.secretKey(), payload, timestamp);

        HttpURLConnection conn = (HttpURLConnection) new URL(resolvedUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("PUT");
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
        conn.setReadTimeout(effectiveTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", contentType == null ? "application/octet-stream" : contentType);
        for (java.util.Map.Entry<String, String> h : signed.entrySet()) {
            if (!"Host".equalsIgnoreCase(h.getKey())) {
                conn.setRequestProperty(h.getKey(), h.getValue());
            }
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code >= 300 && code < 400) {
            throw new IOException("S3 PUT rejected redirect HTTP " + code);
        }
        if (code < 200 || code >= 300) {
            throw new IOException("S3 PUT failed with HTTP " + code);
        }
    }

    static byte[] getS3ObjectInternal(String s3Uri, S3Credentials creds, int timeoutMs,
                                      java.time.Instant timestamp, boolean allowLoopbackForTest) throws IOException {
        java.util.Objects.requireNonNull(creds, "creds");
        String resolvedUrl = resolveS3Url(s3Uri, creds.endpointUrl());
        if (!allowLoopbackForTest) {
            validateHttpEndpoint(resolvedUrl);
        }
        URI uri = URI.create(resolvedUrl);
        String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
        String canonicalUri = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        String canonicalQuery = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        java.util.Map<String, String> signed = S3SigV4Signer.signHeaders(
                "GET", host, canonicalUri, canonicalQuery,
                creds.region(), creds.accessKey(), creds.secretKey(), new byte[0], timestamp);

        HttpURLConnection conn = (HttpURLConnection) new URL(resolvedUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        int effectiveTimeoutMs = Math.max(1000, timeoutMs);
        conn.setConnectTimeout(Math.min(effectiveTimeoutMs, 10_000));
        conn.setReadTimeout(effectiveTimeoutMs);
        for (java.util.Map.Entry<String, String> h : signed.entrySet()) {
            if (!"Host".equalsIgnoreCase(h.getKey())) {
                conn.setRequestProperty(h.getKey(), h.getValue());
            }
        }
        int code = conn.getResponseCode();
        if (code >= 300 && code < 400) {
            conn.disconnect();
            throw new IOException("S3 GET rejected redirect HTTP " + code);
        }
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("S3 GET failed with HTTP " + code);
        }
        final long maxObjectBytes = 128L * 1024L * 1024L;
        try (InputStream is = conn.getInputStream();
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            long total = 0L;
            int n;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > maxObjectBytes) {
                    throw new IOException("S3 GET object exceeds maximum allowed size (" + maxObjectBytes + " bytes)");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    static String resolveS3Url(String s3Uri, String endpointUrl) {
        StorageLocation loc = parseUri(s3Uri);
        if (loc.scheme() == Scheme.HTTP || loc.scheme() == Scheme.HTTPS) {
            return s3Uri.trim();
        }
        if (loc.scheme() == Scheme.S3 || loc.scheme() == Scheme.MINIO || loc.scheme() == Scheme.OSS) {
            String base = endpointUrl.endsWith("/") ? endpointUrl.substring(0, endpointUrl.length() - 1) : endpointUrl;
            String key = loc.objectKey().startsWith("/") ? loc.objectKey().substring(1) : loc.objectKey();
            return base + "/" + loc.bucketOrHost() + "/" + key;
        }
        throw new IllegalArgumentException("Unsupported S3 URI scheme: " + loc.scheme());
    }

    private static void validateHttpEndpoint(String rawUrl) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(rawUrl, "Storage endpoint");
    }
}
