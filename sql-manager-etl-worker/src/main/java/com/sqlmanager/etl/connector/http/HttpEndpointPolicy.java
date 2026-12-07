package com.sqlmanager.etl.connector.http;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class HttpEndpointPolicy {
    public static final String SPECIAL_REGISTRY_DATE = "2025-10-09";
    public static final int MAX_URL_LENGTH = 4096;
    public static final int MAX_ORIGINS = 32;
    public static final int MAX_RESOLVED_ADDRESSES = 16;
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern LEGACY_NUMERIC_HOST = Pattern.compile("(?:0x[0-9a-f]+|[0-9]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+)){0,3}");
    // Special-use blocks remain denied even when a registry entry is globally reachable.
    private static final List<Cidr> DENIED = List.of(
            cidr("0.0.0.0/8"), cidr("10.0.0.0/8"), cidr("100.64.0.0/10"),
            cidr("127.0.0.0/8"), cidr("169.254.0.0/16"), cidr("172.16.0.0/12"),
            cidr("192.0.0.0/24"), cidr("192.0.2.0/24"), cidr("192.31.196.0/24"),
            cidr("192.52.193.0/24"), cidr("192.88.99.0/24"), cidr("192.168.0.0/16"),
            cidr("192.175.48.0/24"), cidr("198.18.0.0/15"), cidr("198.51.100.0/24"),
            cidr("203.0.113.0/24"), cidr("224.0.0.0/4"), cidr("240.0.0.0/4"),
            cidr("168.63.129.16/32"), cidr("2001::/23"), cidr("2001:db8::/32"),
            cidr("2002::/16"), cidr("2620:4f:8000::/48"), cidr("3ffe::/16"), cidr("3fff::/20"));

    private final Set<Origin> allowedOrigins;
    private final Resolver resolver;

    public HttpEndpointPolicy(Set<String> origins, Resolver resolver) {
        if (origins == null || origins.isEmpty() || origins.size() > MAX_ORIGINS || resolver == null) {
            throw failure(Code.INVALID_CONFIGURATION);
        }
        Set<Origin> normalized = new HashSet<>();
        for (String origin : origins) {
            Parsed parsed = parse(origin);
            if (!parsed.uri().getRawPath().equals("/") || parsed.uri().getRawQuery() != null) {
                throw failure(Code.INVALID_CONFIGURATION);
            }
            if (parsed.literal() != null && !isPublicAddress(parsed.literal().getAddress())) {
                throw failure(Code.ADDRESS_NOT_PUBLIC);
            }
            normalized.add(parsed.origin());
        }
        this.allowedOrigins = Collections.unmodifiableSet(normalized);
        this.resolver = resolver;
    }

    public static String canonicalUrl(String value) {
        Parsed parsed = parse(value);
        if (parsed.literal() != null && !isPublicAddress(parsed.literal().getAddress())) {
            throw failure(Code.ADDRESS_NOT_PUBLIC);
        }
        return parsed.uri().toASCIIString();
    }

    public static String canonicalOrigin(String value) {
        Parsed parsed = parse(canonicalUrl(value));
        try {
            return new URI(parsed.uri().getScheme(), null, parsed.uri().getHost(), parsed.uri().getPort(), "/", null, null).toASCIIString();
        } catch (URISyntaxException impossible) {
            throw failure(Code.INVALID_URL);
        }
    }

    public ValidatedTarget authorize(String requestUrl) {
        Parsed parsed = parse(requestUrl);
        if (!allowedOrigins.contains(parsed.origin())) {
            throw failure(Code.ORIGIN_NOT_ALLOWED);
        }
        InetAddress[] resolved;
        if (parsed.literal() != null) {
            resolved = new InetAddress[]{parsed.literal()};
        } else {
            try {
                resolved = resolver.resolve(parsed.origin().host());
            } catch (UnknownHostException | RuntimeException ignored) {
                throw failure(Code.DNS_FAILED);
            }
        }
        if (resolved == null || resolved.length == 0) {
            throw failure(Code.DNS_FAILED);
        }
        if (resolved.length > MAX_RESOLVED_ADDRESSES) {
            throw failure(Code.DNS_RESULT_LIMIT);
        }
        List<InetAddress> pinned = new ArrayList<>(resolved.length);
        Set<String> seen = new HashSet<>();
        for (InetAddress address : resolved) {
            if (address == null || address instanceof Inet6Address v6 && v6.getScopeId() != 0) {
                throw failure(Code.DNS_FAILED);
            }
            byte[] bytes = address.getAddress();
            if (!isPublicAddress(bytes)) {
                throw failure(Code.ADDRESS_NOT_PUBLIC);
            }
            try {
                InetAddress copy = InetAddress.getByAddress(parsed.origin().host(), bytes);
                if (seen.add(copy.getHostAddress())) {
                    pinned.add(copy);
                }
            } catch (UnknownHostException ignored) {
                throw failure(Code.DNS_FAILED);
            }
        }
        return new ValidatedTarget(parsed.uri(), parsed.origin(), pinned);
    }

    private static Parsed parse(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_URL_LENGTH) {
            throw failure(Code.INVALID_URL);
        }
        URI supplied;
        try {
            supplied = new URI(value);
        } catch (URISyntaxException ignored) {
            throw failure(Code.INVALID_URL);
        }
        String scheme = supplied.getScheme();
        if (scheme == null) throw failure(Code.INVALID_URL);
        scheme = scheme.toLowerCase(Locale.ROOT);
        if ((!scheme.equals("http") && !scheme.equals("https")) || supplied.isOpaque()
                || supplied.getRawUserInfo() != null || supplied.getRawFragment() != null
                || supplied.getHost() == null || supplied.getRawAuthority().indexOf('%') >= 0) {
            throw failure(Code.INVALID_URL);
        }
        String rawHost = supplied.getHost();
        String host = rawHost.startsWith("[") && rawHost.endsWith("]")
                ? rawHost.substring(1, rawHost.length() - 1) : rawHost;
        host = host.toLowerCase(Locale.ROOT);
        String authorityHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        int explicitPort = supplied.getPort();
        if (explicitPort == 0 || explicitPort > 65535 || explicitPort < -1
                || !supplied.getRawAuthority().equalsIgnoreCase(authorityHost
                + (explicitPort < 0 ? "" : ":" + explicitPort))) {
            throw failure(Code.INVALID_URL);
        }
        InetAddress literal = null;
        if (host.indexOf(':') >= 0) {
            if (!host.matches("[0-9a-f:]+")) throw failure(Code.INVALID_URL);
            literal = literal(host);
            if (!(literal instanceof Inet6Address)) throw failure(Code.ADDRESS_NOT_PUBLIC);
            host = literal.getHostAddress();
        } else if (host.matches("[0-9.]+")) {
            String[] octets = host.split("\\.", -1);
            if (octets.length != 4) throw failure(Code.INVALID_URL);
            byte[] bytes = new byte[4];
            for (int i = 0; i < octets.length; i++) {
                String octet = octets[i];
                if (octet.isEmpty() || octet.length() > 3 || octet.length() > 1 && octet.charAt(0) == '0') {
                    throw failure(Code.INVALID_URL);
                }
                int number = Integer.parseInt(octet);
                if (number > 255) throw failure(Code.INVALID_URL);
                bytes[i] = (byte) number;
            }
            try {
                literal = InetAddress.getByAddress(bytes);
            } catch (UnknownHostException ignored) {
                throw failure(Code.INVALID_URL);
            }
        } else {
            if (host.length() > 253 || host.indexOf('.') < 0 || LEGACY_NUMERIC_HOST.matcher(host).matches()) {
                throw failure(Code.INVALID_URL);
            }
            for (String label : host.split("\\.", -1)) {
                if (!DNS_LABEL.matcher(label).matches()) throw failure(Code.INVALID_URL);
            }
        }
        int port = explicitPort < 0 ? scheme.equals("https") ? 443 : 80 : explicitPort;
        Origin origin = new Origin(scheme, host, port);
        String path = supplied.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        String canonicalHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        String canonical = scheme + "://" + canonicalHost
                + (port == (scheme.equals("https") ? 443 : 80) ? "" : ":" + port)
                + path + (supplied.getRawQuery() == null ? "" : "?" + supplied.getRawQuery());
        try {
            URI uri = new URI(canonical);
            if (uri.toASCIIString().length() > MAX_URL_LENGTH) throw failure(Code.INVALID_URL);
            return new Parsed(uri, origin, literal);
        } catch (URISyntaxException ignored) {
            throw failure(Code.INVALID_URL);
        }
    }

    static boolean isPublicAddress(byte[] address) {
        if (address == null || address.length != 4 && address.length != 16) return false;
        if (address.length == 16 && (address[0] & 0xe0) != 0x20) return false;
        for (Cidr cidr : DENIED) {
            if (cidr.contains(address)) return false;
        }
        return true;
    }

    private static InetAddress literal(String value) {
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException ignored) {
            throw failure(Code.INVALID_URL);
        }
    }

    private static Cidr cidr(String value) {
        int split = value.indexOf('/');
        return new Cidr(literal(value.substring(0, split)).getAddress(), Integer.parseInt(value.substring(split + 1)));
    }

    private static PolicyException failure(Code code) {
        return new PolicyException(code);
    }

    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public enum Code {
        INVALID_CONFIGURATION, INVALID_URL, ORIGIN_NOT_ALLOWED, DNS_FAILED, DNS_RESULT_LIMIT, ADDRESS_NOT_PUBLIC
    }

    public static final class PolicyException extends IllegalArgumentException {
        private final Code code;

        private PolicyException(Code code) {
            super(code.name());
            this.code = code;
        }

        public Code code() {
            return code;
        }
    }

    public static final class ValidatedTarget {
        private final URI uri;
        private final Origin origin;
        private final List<InetAddress> addresses;

        private ValidatedTarget(URI uri, Origin origin, List<InetAddress> addresses) {
            this.uri = uri;
            this.origin = origin;
            this.addresses = List.copyOf(addresses);
        }

        public URI uri() {
            return uri;
        }

        public String host() {
            return origin.host();
        }

        public int port() {
            return origin.port();
        }

        public boolean secure() {
            return origin.scheme().equals("https");
        }

        public List<InetAddress> pinnedAddresses() {
            return addresses;
        }
    }

    private record Origin(String scheme, String host, int port) { }
    private record Parsed(URI uri, Origin origin, InetAddress literal) { }
    private record Cidr(byte[] prefix, int bits) {
        boolean contains(byte[] address) {
            if (prefix.length != address.length) return false;
            int fullBytes = bits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (prefix[i] != address[i]) return false;
            }
            int remainder = bits % 8;
            return remainder == 0 || ((prefix[fullBytes] ^ address[fullBytes]) & (0xff << (8 - remainder))) == 0;
        }
    }
}
