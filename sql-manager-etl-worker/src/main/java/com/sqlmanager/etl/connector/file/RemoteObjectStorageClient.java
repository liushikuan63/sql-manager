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

    private static void validateHttpEndpoint(String rawUrl) throws IOException {
        com.sqlmanager.etl.runtime.WorkerNetworkGuard.validateHttpUrl(rawUrl, "Storage endpoint");
    }
}
