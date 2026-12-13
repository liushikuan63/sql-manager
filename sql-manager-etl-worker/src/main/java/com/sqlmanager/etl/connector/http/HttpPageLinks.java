package com.sqlmanager.etl.connector.http;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** A bounded, deliberately strict subset of Link pagination; never a redirect or an authentication channel. */
final class HttpPageLinks {
    private static final int MAX_HEADER_CHARS = 16_384;
    private static final int MAX_LINKS = 128;
    private static final Set<String> PRIVATE_KEYS = Set.of("auth", "authkey", "key", "code", "pwd", "passwd",
            "username", "sig", "sas", "googleaccessid");
    private HttpPageLinks() { }

    static String next(List<String> headers, String current, String origin) throws IOException {
        if (headers == null || headers.size() > MAX_LINKS) throw invalid();
        int chars = 0;
        int links = 0;
        String next = null;
        for (String header : headers) {
            if (header == null || header.isBlank() || (chars += header.length()) > MAX_HEADER_CHARS) throw invalid();
            for (String entry : split(header, ',')) {
                if (++links > MAX_LINKS) throw invalid();
                String value = entry.trim();
                int end = value.indexOf('>');
                if (!value.startsWith("<") || end < 2) throw invalid();
                String reference = value.substring(1, end);
                if (reference.indexOf('<') >= 0 || reference.indexOf('>') >= 0
                        || reference.length() > HttpEndpointPolicy.MAX_URL_LENGTH) throw invalid();
                String rest = value.substring(end + 1).trim();
                boolean isNext = false;
                boolean relationSeen = false;
                if (!rest.isEmpty()) {
                    if (!rest.startsWith(";")) throw invalid();
                    for (String parameter : split(rest.substring(1), ';')) {
                        int equal = parameter.indexOf('=');
                        if (equal < 1) throw invalid();
                        String name = parameter.substring(0, equal).trim().toLowerCase(Locale.ROOT);
                        if (!token(name) || name.equals("anchor")) throw invalid();
                        String argument = argument(parameter.substring(equal + 1).trim());
                        if (name.equals("rel")) {
                            if (relationSeen || argument.isBlank()) throw invalid();
                            relationSeen = true;
                            for (String relation : argument.split("[ \\t]+")) {
                                if (relation.equalsIgnoreCase("next")) isNext = true;
                            }
                        }
                    }
                }
                if (isNext) {
                    if (next != null) throw invalid();
                    next = resolve(current, reference, origin);
                }
            }
        }
        return next;
    }

    private static List<String> split(String text, char delimiter) throws IOException {
        List<String> parts = new ArrayList<>();
        int start = 0;
        boolean quoted = false;
        boolean angle = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 32 && c != '\t') || c == 127) throw invalid();
            if (escaped) { escaped = false; continue; }
            if (quoted && c == '\\') { escaped = true; continue; }
            if (!angle && c == '"') quoted = !quoted;
            if (!quoted) {
                if (c == '<') { if (angle) throw invalid(); angle = true; }
                else if (c == '>') { if (!angle) throw invalid(); angle = false; }
                else if (c == delimiter && !angle) {
                    parts.add(text.substring(start, i));
                    start = i + 1;
                }
            }
        }
        if (quoted || angle || escaped) throw invalid();
        parts.add(text.substring(start));
        return parts;
    }

    private static String argument(String value) throws IOException {
        if (value.startsWith("\"")) {
            if (value.length() < 2 || !value.endsWith("\"")) throw invalid();
            StringBuilder result = new StringBuilder();
            for (int i = 1; i < value.length() - 1; i++) {
                char c = value.charAt(i);
                if (c == '\\') {
                    if (++i >= value.length() - 1) throw invalid();
                    c = value.charAt(i);
                } else if (c == '"') throw invalid();
                result.append(c);
            }
            return result.toString();
        }
        if (!token(value)) throw invalid();
        return value;
    }

    private static boolean token(String value) {
        return !value.isEmpty() && value.matches("[!#$%&'*+.^_`|~0-9A-Za-z:-]+");
    }

    private static String resolve(String current, String reference, String origin) throws IOException {
        try {
            URI base = new URI(current);
            URI relative = new URI(reference);
            // URI.resolve("?page=2") drops the last path segment on the JDK; preserve it explicitly.
            URI resolved = !relative.isAbsolute() && relative.getRawAuthority() == null
                    && relative.getRawPath().isEmpty() && relative.getRawQuery() != null
                    ? new URI(base.getScheme() + "://" + base.getRawAuthority() + base.getRawPath()
                            + "?" + relative.getRawQuery() + (relative.getRawFragment() == null ? "" : "#" + relative.getRawFragment()))
                    : base.resolve(relative);
            String canonical = HttpEndpointPolicy.canonicalUrl(resolved.normalize().toASCIIString());
            if (!origin.equals(HttpEndpointPolicy.canonicalOrigin(canonical))) throw invalid();
            validateQuery(new URI(canonical).getRawQuery());
            return canonical;
        } catch (URISyntaxException | IllegalArgumentException ignored) {
            throw invalid();
        }
    }

    private static void validateQuery(String query) throws IOException {
        if (query == null || query.isEmpty()) return;
        for (String parameter : query.split("[&;]", -1)) {
            String key = parameter.split("=", 2)[0];
            for (int depth = 0; ; depth++) {
                String normalized = key.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
                if (normalized.contains("token") || normalized.contains("secret") || normalized.contains("password")
                        || normalized.contains("credential") || normalized.contains("apikey") || normalized.contains("accesskey")
                        || normalized.contains("privatekey") || normalized.contains("session") || normalized.contains("signature")
                        || normalized.contains("authorization") || normalized.contains("cookie") || normalized.contains("bearer")
                        || PRIVATE_KEYS.contains(normalized)) throw invalid();
                if (key.indexOf('%') < 0 && key.indexOf('+') < 0) break;
                if (depth >= 8) throw invalid();
                String decoded = URLDecoder.decode(key, StandardCharsets.UTF_8);
                if (decoded.equals(key)) break;
                key = decoded;
            }
        }
    }

    private static IOException invalid() { return new IOException("HTTP_PAGE_LINK"); }
}
