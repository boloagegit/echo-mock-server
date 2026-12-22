package com.echo.config;

import org.springframework.http.MediaType;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Which mock requests may skip the Servlet chain, and how responses are labelled; the same on every HTTP server. */
final class MockFastPathRules {
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH");

    private MockFastPathRules() { }

    static boolean supportsMethod(String method) { return METHODS.contains(method); }

    /** Encoded, ambiguous or relative paths keep the Servlet firewall. */
    static boolean isPlainMockPath(String path) {
        return path.startsWith("/mock/")
                && path.indexOf('%') < 0 && path.indexOf(';') < 0 && path.indexOf('\\') < 0
                && !path.contains("//") && !path.contains("/./") && !path.contains("/../")
                && !path.endsWith("/.") && !path.endsWith("/..");
    }

    static boolean isForwardedHeader(String name) {
        return name.equalsIgnoreCase("Forwarded") || name.regionMatches(true, 0, "X-Forwarded-", 0, 12);
    }

    static boolean isPrintableAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c > 126) return false;
        }
        return true;
    }

    /** True for an Accept value that asks for SSE, or that cannot be parsed. */
    static boolean needsSseNegotiation(String accept) {
        if (!containsIgnoreCase(accept, "event-stream")) return false;
        try {
            for (MediaType type : MediaType.parseMediaTypes(accept)) {
                if (type.getType().equalsIgnoreCase("text") && type.getSubtype().equalsIgnoreCase("event-stream")
                        && type.getQualityValue() > 0) return true;
            }
            return false;
        } catch (IllegalArgumentException invalid) {
            return true;
        }
    }

    /** Charset for the request body, or null when the content type needs the Servlet chain. */
    static Charset bodyCharset(String contentType) {
        if (contentType == null || isCommonUtf8ContentType(contentType)) return StandardCharsets.UTF_8;
        try {
            MediaType type = MediaType.parseMediaType(contentType);
            if (type.getType().equalsIgnoreCase("multipart")
                    || MediaType.APPLICATION_FORM_URLENCODED.isCompatibleWith(type)) return null;
            return type.getCharset() == null ? StandardCharsets.UTF_8 : type.getCharset();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean isCommonUtf8ContentType(String ct) {
        return "application/json".equalsIgnoreCase(ct)
                || "application/json; charset=utf-8".equalsIgnoreCase(ct)
                || "application/json;charset=utf-8".equalsIgnoreCase(ct)
                || "application/xml".equalsIgnoreCase(ct)
                || "application/xml; charset=utf-8".equalsIgnoreCase(ct)
                || "application/xml;charset=utf-8".equalsIgnoreCase(ct)
                || "text/plain".equalsIgnoreCase(ct)
                || "text/plain; charset=utf-8".equalsIgnoreCase(ct)
                || "text/plain;charset=utf-8".equalsIgnoreCase(ct);
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        int len = needle.length();
        int max = haystack.length() - len;
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, len)) {
                return true;
            }
        }
        return false;
    }

    static String responseContentType(String value) {
        int first = 0;
        while (first < value.length() && value.charAt(first) <= ' ') first++;
        return responseContentType(first == value.length() ? 0 : value.charAt(first));
    }

    static String responseContentType(char character) {
        return character == '{' || character == '[' ? "application/json" :
                character == '<' ? "application/xml;charset=UTF-8" : "text/plain;charset=UTF-8";
    }
}
