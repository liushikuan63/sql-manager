package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.UnsupportedEncodingException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

@Component
public final class EtlHttpPolicy {
    private static final String POLICY_ID = "http-public-v1";
    private static final int MAX_URL_LENGTH = 4096;
    private static final int MAX_ORIGINS = 32;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern LEGACY_NUMERIC_HOST = Pattern.compile(
            "(?:0x[0-9a-f]+|[0-9]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+)){0,3}");
    private static final List<Cidr> DENIED = Collections.unmodifiableList(Arrays.asList(
            cidr("0.0.0.0/8"), cidr("10.0.0.0/8"), cidr("100.64.0.0/10"),
            cidr("127.0.0.0/8"), cidr("169.254.0.0/16"), cidr("172.16.0.0/12"),
            cidr("192.0.0.0/24"), cidr("192.0.2.0/24"), cidr("192.31.196.0/24"),
            cidr("192.52.193.0/24"), cidr("192.88.99.0/24"), cidr("192.168.0.0/16"),
            cidr("192.175.48.0/24"), cidr("198.18.0.0/15"), cidr("198.51.100.0/24"),
            cidr("203.0.113.0/24"), cidr("224.0.0.0/4"), cidr("240.0.0.0/4"),
            cidr("168.63.129.16/32"), cidr("2001::/23"), cidr("2001:db8::/32"),
            cidr("2002::/16"), cidr("2620:4f:8000::/48"), cidr("3ffe::/16"), cidr("3fff::/20")));

    private final List<String> allowedOrigins;
    private final Set<String> allowedOriginSet;
    private final String policyHash;

    public EtlHttpPolicy(@Value("${sql-manager.etl.http.allowed-origins:}") String configuredOrigins) {
        Set<String> normalized = new TreeSet<>();
        String configuration = configuredOrigins == null ? "" : trimWhitespace(configuredOrigins);
        if (!configuration.isEmpty()) {
            String[] origins = configuration.split(",", -1);
            if (origins.length > MAX_ORIGINS) throw invalidPolicy();
            for (String origin : origins) {
                Parsed parsed;
                try {
                    parsed = parse(trimWhitespace(origin));
                } catch (EtlFlowException ignored) {
                    throw invalidPolicy();
                }
                if (!"/".equals(parsed.path) || parsed.query != null || !normalized.add(parsed.origin)) {
                    throw invalidPolicy();
                }
            }
        }
        allowedOrigins = Collections.unmodifiableList(new ArrayList<>(normalized));
        allowedOriginSet = Collections.unmodifiableSet(new HashSet<>(normalized));
        ArrayNode canonical = JSON.createArrayNode();
        for (String origin : allowedOrigins) canonical.add(origin);
        policyHash = EtlJdbcCompiler.hash(canonical.toString());
    }

    static String persistenceUrl(String requestUrl) {
        return parse(requestUrl).url;
    }

    public Map<String, Object> freeze(String requestUrl) {
        Parsed parsed = authorize(requestUrl);
        Map<String, Object> frozen = new LinkedHashMap<>();
        frozen.put("url", parsed.url);
        frozen.put("origin", parsed.origin);
        frozen.put("policyId", POLICY_ID);
        frozen.put("policyHash", policyHash);
        return Collections.unmodifiableMap(frozen);
    }

    public Map<String, Object> bootstrap(String requestUrl, String frozenOrigin, String policyId, String policyHash) {
        if (!POLICY_ID.equals(policyId) || !this.policyHash.equals(policyHash)) throw changedPolicy();
        Parsed parsed;
        try {
            parsed = authorize(requestUrl);
        } catch (EtlFlowException ignored) {
            throw changedPolicy();
        }
        if (!parsed.origin.equals(frozenOrigin)) throw changedPolicy();
        Map<String, Object> bootstrap = new LinkedHashMap<>();
        bootstrap.put("policyId", POLICY_ID);
        bootstrap.put("policyHash", this.policyHash);
        bootstrap.put("allowedOrigins", allowedOrigins);
        return Collections.unmodifiableMap(bootstrap);
    }

    private Parsed authorize(String requestUrl) {
        if (allowedOrigins.isEmpty()) throw new EtlFlowException("ETL_HTTP_DISABLED", 422);
        Parsed parsed = parse(requestUrl);
        if (!allowedOriginSet.contains(parsed.origin)) {
            throw new EtlFlowException("ETL_HTTP_ORIGIN_NOT_ALLOWED", 422);
        }
        return parsed;
    }

    private static Parsed parse(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_URL_LENGTH) throw invalidUrl();
        URI supplied;
        try {
            supplied = new URI(value);
        } catch (URISyntaxException ignored) {
            throw invalidUrl();
        }
        String scheme = supplied.getScheme();
        if (scheme == null) throw invalidUrl();
        scheme = scheme.toLowerCase(Locale.ROOT);
        String authority = supplied.getRawAuthority();
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || supplied.isOpaque()
                || supplied.getRawUserInfo() != null || supplied.getRawFragment() != null
                || supplied.getHost() == null || authority == null || authority.indexOf('%') >= 0) {
            throw invalidUrl();
        }
        String rawHost = supplied.getHost();
        String host = rawHost.startsWith("[") && rawHost.endsWith("]")
                ? rawHost.substring(1, rawHost.length() - 1) : rawHost;
        host = host.toLowerCase(Locale.ROOT);
        String authorityHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        int explicitPort = supplied.getPort();
        if (explicitPort == 0 || explicitPort > 65535 || explicitPort < -1
                || !authority.equalsIgnoreCase(authorityHost + (explicitPort < 0 ? "" : ":" + explicitPort))) {
            throw invalidUrl();
        }
        byte[] literal = null;
        if (host.indexOf(':') >= 0) {
            Inet6Address address = ipv6(host);
            literal = address.getAddress();
            host = address.getHostAddress();
        } else if (host.matches("[0-9.]+")) {
            literal = ipv4(host);
        } else {
            if (host.length() > 253 || host.indexOf('.') < 0 || LEGACY_NUMERIC_HOST.matcher(host).matches()) {
                throw invalidUrl();
            }
            for (String label : host.split("\\.", -1)) {
                if (!DNS_LABEL.matcher(label).matches()) throw invalidUrl();
            }
        }
        if (literal != null && !isPublicAddress(literal)) throw invalidUrl();
        int defaultPort = "https".equals(scheme) ? 443 : 80;
        int port = explicitPort < 0 ? defaultPort : explicitPort;
        String canonicalHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        String base = scheme + "://" + canonicalHost + (port == defaultPort ? "" : ":" + port);
        String path = supplied.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        String query = supplied.getRawQuery();
        validateQueryKeys(query);
        String canonical = base + path + (query == null ? "" : "?" + query);
        try {
            String url = new URI(canonical).toASCIIString();
            if (url.length() > MAX_URL_LENGTH) throw invalidUrl();
            return new Parsed(url, base + "/", path, query);
        } catch (URISyntaxException ignored) {
            throw invalidUrl();
        }
    }

    private static void validateQueryKeys(String query) {
        if (query == null || query.isEmpty()) return;
        for (String parameter : query.split("[&;]", -1)) {
            String key = parameter.split("=", 2)[0];
            for (int depth = 0; ; depth++) {
                String normalized = key.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
                if (normalized.contains("token") || normalized.contains("secret") || normalized.contains("password")
                        || normalized.contains("credential") || normalized.contains("apikey") || normalized.contains("accesskey")
                        || normalized.contains("privatekey") || normalized.contains("session") || normalized.contains("signature")
                        || normalized.contains("authorization") || normalized.contains("cookie") || normalized.contains("bearer")
                        || Arrays.asList("auth", "authkey", "key", "code", "pwd", "passwd", "username", "sig", "sas", "googleaccessid").contains(normalized)) {
                    throw invalidUrl();
                }
                if (key.indexOf('%') < 0 && key.indexOf('+') < 0) break;
                if (depth >= 8) throw invalidUrl();
                try {
                    String decoded = URLDecoder.decode(key, "UTF-8");
                    if (decoded.equals(key)) break;
                    key = decoded;
                } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
                    throw invalidUrl();
                }
            }
        }
    }

    private static byte[] ipv4(String host) {
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) throw invalidUrl();
        byte[] address = new byte[4];
        for (int i = 0; i < octets.length; i++) {
            String octet = octets[i];
            if (!octet.matches("[0-9]{1,3}") || octet.length() > 1 && octet.charAt(0) == '0') {
                throw invalidUrl();
            }
            int number = Integer.parseInt(octet);
            if (number > 255) throw invalidUrl();
            address[i] = (byte) number;
        }
        return address;
    }

    private static Inet6Address ipv6(String host) {
        if (host.indexOf(':') < 0 || !host.matches("[0-9a-f:]+")) throw invalidUrl();
        try {
            InetAddress address = InetAddress.getByName(host);
            if (!(address instanceof Inet6Address) || ((Inet6Address) address).getScopeId() != 0) {
                throw invalidUrl();
            }
            return (Inet6Address) address;
        } catch (UnknownHostException ignored) {
            throw invalidUrl();
        }
    }

    private static boolean isPublicAddress(byte[] address) {
        if (address.length == 16 && (address[0] & 0xe0) != 0x20) return false;
        for (Cidr denied : DENIED) {
            if (denied.contains(address)) return false;
        }
        return true;
    }

    private static Cidr cidr(String value) {
        int split = value.indexOf('/');
        String host = value.substring(0, split);
        return new Cidr(host.indexOf(':') < 0 ? ipv4(host) : ipv6(host).getAddress(),
                Integer.parseInt(value.substring(split + 1)));
    }

    private static String trimWhitespace(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && whitespace(value.charAt(start))) start++;
        while (end > start && whitespace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean whitespace(char value) {
        return Character.isWhitespace(value) || Character.isSpaceChar(value);
    }

    private static EtlFlowException invalidPolicy() {
        return new EtlFlowException("ETL_HTTP_POLICY_INVALID", 503);
    }

    private static EtlFlowException invalidUrl() {
        return new EtlFlowException("ETL_HTTP_URL_INVALID", 422);
    }

    private static EtlFlowException changedPolicy() {
        return new EtlFlowException("ETL_HTTP_POLICY_CHANGED", 409);
    }

    private static final class Parsed {
        private final String url;
        private final String origin;
        private final String path;
        private final String query;

        private Parsed(String url, String origin, String path, String query) {
            this.url = url;
            this.origin = origin;
            this.path = path;
            this.query = query;
        }
    }

    private static final class Cidr {
        private final byte[] prefix;
        private final int bits;

        private Cidr(byte[] prefix, int bits) {
            this.prefix = prefix;
            this.bits = bits;
        }

        private boolean contains(byte[] address) {
            if (prefix.length != address.length) return false;
            int fullBytes = bits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (prefix[i] != address[i]) return false;
            }
            int remainder = bits % 8;
            return remainder == 0
                    || ((prefix[fullBytes] ^ address[fullBytes]) & (0xff << (8 - remainder))) == 0;
        }
    }
}
