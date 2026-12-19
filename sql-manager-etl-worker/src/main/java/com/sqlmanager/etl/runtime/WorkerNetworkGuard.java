package com.sqlmanager.etl.runtime;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

/**
 * Shared network SSRF guard for worker outbound transports, object storage, and NoSQL sinks.
 * Unconditionally blocks cloud metadata endpoints, link-local, multicast, unspecified,
 * IPv6 Unique Local (fc00::/7 including AWS IMDSv2 fd00:ec2::254), and CGNAT (100.64.0.0/10).
 */
public final class WorkerNetworkGuard {

    private WorkerNetworkGuard() {
    }

    public static void validateHttpUrl(String rawUrl, String label) throws IOException {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            throw new IOException(label + " invalid URL: " + e.getMessage(), e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IOException(label + " blocked scheme (only http/https allowed): " + scheme);
        }
        validateHost(uri.getHost(), label);
    }

    public static void validateHost(String host, String label) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IOException(label + " missing host");
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if ("metadata.google.internal".equals(lower)
                || "169.254.169.254".equals(lower)
                || "169.254.170.2".equals(lower)
                || "0.0.0.0".equals(lower)
                || lower.contains("fd00:ec2::254")) {
            throw new IOException(label + " blocked host (cloud metadata / unspecified host)");
        }
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (addr.isLinkLocalAddress()
                    || addr.isAnyLocalAddress()
                    || addr.isMulticastAddress()
                    || isIpv6UniqueLocal(addr)
                    || isCgnatAddress(addr)) {
                throw new IOException(label + " blocked target address (link-local / ULA / CGNAT / metadata / multicast)");
            }
        }
    }

    private static boolean isIpv6UniqueLocal(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        if (bytes == null || bytes.length != 16) {
            return false;
        }
        int first = bytes[0] & 0xFF;
        return (first & 0xFE) == 0xFC;
    }

    private static boolean isCgnatAddress(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        if (bytes == null || bytes.length != 4) {
            return false;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        return b0 == 100 && (b1 & 0xC0) == 64;
    }
}
