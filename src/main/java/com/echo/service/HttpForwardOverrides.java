package com.echo.service;

import com.echo.pipeline.MockRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates, normalizes, and applies structured HTTP forwarding request overrides ({@code forwardOverrides}).
 * <p>
 * Supported fields:
 * <ul>
 *   <li>{@code path}: replacement request path (must start with {@code /}, no query/fragment/traversal)</li>
 *   <li>{@code setHeaders}: map of request headers to add or override</li>
 *   <li>{@code removeHeaders}: list of request header names to strip (case-insensitive)</li>
 *   <li>{@code setQuery}: map of query parameters to add or override</li>
 *   <li>{@code removeQuery}: list of query parameter names to strip</li>
 * </ul>
 */
public final class HttpForwardOverrides {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_JSON_CHARS = 16 * 1024;
    private static final int MAX_PATH_LENGTH = 2048;
    private static final int MAX_ENTRIES = 50;
    private static final int MAX_HEADER_NAME_LENGTH = 128;
    private static final int MAX_HEADER_VALUE_LENGTH = 4096;
    private static final int MAX_QUERY_KEY_LENGTH = 256;
    private static final int MAX_QUERY_VALUE_LENGTH = 2048;

    private static final Pattern HTTP_TOKEN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");

    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "path", "setHeaders", "removeHeaders", "setQuery", "removeQuery");

    /** Transport-critical and hop-by-hop headers that rules may not override. */
    private static final Set<String> BLOCKED_HEADERS = Set.of(
            "host", "content-length", "connection", "keep-alive",
            "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade",
            "x-original-host");

    private HttpForwardOverrides() {
    }

    private record Spec(
            String path,
            Map<String, String> setHeaders,
            List<String> removeHeaders,
            Map<String, String> setQuery,
            List<String> removeQuery) {

        private Spec {
            setHeaders = setHeaders == null || setHeaders.isEmpty()
                    ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(setHeaders));
            removeHeaders = removeHeaders == null || removeHeaders.isEmpty()
                    ? List.of() : List.copyOf(removeHeaders);
            setQuery = setQuery == null || setQuery.isEmpty()
                    ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(setQuery));
            removeQuery = removeQuery == null || removeQuery.isEmpty()
                    ? List.of() : List.copyOf(removeQuery);
        }

        private boolean isEmpty() {
            return path == null
                    && setHeaders.isEmpty()
                    && removeHeaders.isEmpty()
                    && setQuery.isEmpty()
                    && removeQuery.isEmpty();
        }
    }

    /** Parse stored JSON into a {@link JsonNode} for DTO responses; returns null when absent. */
    public static JsonNode read(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(stored);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** Validate and normalize a {@link JsonNode} into canonical {@link JsonNode}, or null when empty. */
    public static JsonNode normalizeNode(JsonNode raw) {
        Spec spec = parseAndValidate(raw);
        if (spec == null || spec.isEmpty()) {
            return null;
        }
        return toJsonNode(spec);
    }

    /** Validate and serialize a {@link JsonNode} to compact canonical JSON for persistence, or null when empty. */
    public static String toStored(JsonNode raw) {
        JsonNode normalized = normalizeNode(raw);
        if (normalized == null) {
            return null;
        }
        try {
            String json = MAPPER.writeValueAsString(normalized);
            if (json.length() > MAX_JSON_CHARS) {
                throw new IllegalArgumentException("forwardOverrides exceeds maximum size of " + MAX_JSON_CHARS + " characters");
            }
            return json;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Unable to serialize forwardOverrides", e);
        }
    }

    private static final Cache<String, Spec> PARSED_SPEC_CACHE = Caffeine.newBuilder()
            .maximumSize(2_048)
            .build();

    private static final Spec EMPTY_SPEC = new Spec(null, Map.of(), List.of(), Map.of(), List.of());

    private static Spec parseStoredSpec(String storedOverrides) {
        try {
            Spec parsed = parseAndValidate(MAPPER.readTree(storedOverrides));
            if (parsed == null || parsed.isEmpty()) {
                return EMPTY_SPEC;
            }
            return new Spec(
                    parsed.path(),
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parsed.setHeaders())),
                    List.copyOf(parsed.removeHeaders()),
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parsed.setQuery())),
                    List.copyOf(parsed.removeQuery()));
        } catch (Exception e) {
            throw new IllegalStateException("Invalid stored forwardOverrides", e);
        }
    }

    /** Apply stored overrides to an outgoing {@link MockRequest}. */
    public static MockRequest apply(MockRequest request, String storedOverrides) {
        if (request == null || storedOverrides == null || storedOverrides.isBlank()) {
            return request;
        }
        Spec spec = PARSED_SPEC_CACHE.get(storedOverrides, HttpForwardOverrides::parseStoredSpec);
        if (spec == null || spec.isEmpty()) {
            return request;
        }

        MockRequest.MockRequestBuilder builder = request.toBuilder();
        if (spec.path() != null) {
            builder.path(spec.path());
        }
        if (!spec.removeHeaders().isEmpty() || !spec.setHeaders().isEmpty()) {
            builder.headers(applyHeaders(request.getHeaders(), spec.removeHeaders(), spec.setHeaders()));
        }
        if (!spec.removeQuery().isEmpty() || !spec.setQuery().isEmpty()) {
            builder.queryString(applyQuery(request.getQueryString(), spec.removeQuery(), spec.setQuery()));
        }
        return builder.build();
    }

    static Spec parseAndValidate(JsonNode raw) {
        if (raw == null || raw.isNull()) {
            return null;
        }
        if (!raw.isObject()) {
            throw new IllegalArgumentException("forwardOverrides must be a JSON object");
        }
        Iterator<String> names = raw.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            if (!ALLOWED_FIELDS.contains(field)) {
                throw new IllegalArgumentException("Unknown forwardOverrides field: " + field);
            }
        }

        String path = parsePath(raw.get("path"));
        Map<String, String> setHeaders = parseHeadersMap(raw.get("setHeaders"));
        List<String> removeHeaders = parseHeaderNamesList(raw.get("removeHeaders"));
        Map<String, String> setQuery = parseQueryMap(raw.get("setQuery"));
        List<String> removeQuery = parseQueryNamesList(raw.get("removeQuery"));
        return new Spec(path, setHeaders, removeHeaders, setQuery, removeQuery);
    }

    private static String parsePath(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException("forwardOverrides.path must be a string");
        }
        String value = node.asText().trim();
        if (value.isEmpty()) {
            return null;
        }
        if (!value.startsWith("/")) {
            throw new IllegalArgumentException("forwardOverrides.path must start with '/'");
        }
        if (value.length() > MAX_PATH_LENGTH) {
            throw new IllegalArgumentException("forwardOverrides.path exceeds maximum length");
        }
        if (value.indexOf('?') >= 0 || value.indexOf('#') >= 0 || value.indexOf('\\') >= 0
                || containsControlOrWhitespace(value)) {
            throw new IllegalArgumentException("forwardOverrides.path must not contain query, fragment, backslash, or whitespace");
        }
        for (String segment : value.split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("forwardOverrides.path must not contain '..' segments");
            }
        }
        return value;
    }

    private static Map<String, String> parseHeadersMap(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("forwardOverrides.setHeaders must be a JSON object");
        }
        Map<String, String> result = new LinkedHashMap<>();
        Set<String> seenLower = new LinkedHashSet<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String name = validateHeaderName(entry.getKey(), "forwardOverrides.setHeaders");
            String lower = name.toLowerCase(Locale.ROOT);
            if (BLOCKED_HEADERS.contains(lower)) {
                throw new IllegalArgumentException("forwardOverrides.setHeaders cannot override restricted header: " + name);
            }
            if (!seenLower.add(lower)) {
                throw new IllegalArgumentException("forwardOverrides.setHeaders contains duplicate header: " + name);
            }
            JsonNode valNode = entry.getValue();
            if (valNode == null || valNode.isNull() || !valNode.isTextual()) {
                throw new IllegalArgumentException("forwardOverrides.setHeaders values must be strings");
            }
            String value = valNode.asText();
            if (value.length() > MAX_HEADER_VALUE_LENGTH || containsCrlf(value)) {
                throw new IllegalArgumentException("Invalid value for header: " + name);
            }
            result.put(name, value);
            if (result.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("forwardOverrides.setHeaders exceeds maximum of " + MAX_ENTRIES + " entries");
            }
        }
        return result;
    }

    private static List<String> parseHeaderNamesList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("forwardOverrides.removeHeaders must be an array of strings");
        }
        List<String> result = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new IllegalArgumentException("forwardOverrides.removeHeaders entries must be strings");
            }
            String name = validateHeaderName(item.asText(), "forwardOverrides.removeHeaders");
            String lower = name.toLowerCase(Locale.ROOT);
            if (seenLower.add(lower)) {
                result.add(name);
            }
            if (result.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("forwardOverrides.removeHeaders exceeds maximum of " + MAX_ENTRIES + " entries");
            }
        }
        return result;
    }

    private static Map<String, String> parseQueryMap(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("forwardOverrides.setQuery must be a JSON object");
        }
        Map<String, String> result = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = validateQueryName(entry.getKey(), "forwardOverrides.setQuery");
            JsonNode valNode = entry.getValue();
            if (valNode == null || valNode.isNull() || !valNode.isTextual()) {
                throw new IllegalArgumentException("forwardOverrides.setQuery values must be strings");
            }
            String value = valNode.asText();
            if (value.length() > MAX_QUERY_VALUE_LENGTH || containsCrlf(value)) {
                throw new IllegalArgumentException("Invalid value for query parameter: " + key);
            }
            result.put(key, value);
            if (result.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("forwardOverrides.setQuery exceeds maximum of " + MAX_ENTRIES + " entries");
            }
        }
        return result;
    }

    private static List<String> parseQueryNamesList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("forwardOverrides.removeQuery must be an array of strings");
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new IllegalArgumentException("forwardOverrides.removeQuery entries must be strings");
            }
            result.add(validateQueryName(item.asText(), "forwardOverrides.removeQuery"));
            if (result.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("forwardOverrides.removeQuery exceeds maximum of " + MAX_ENTRIES + " entries");
            }
        }
        return new ArrayList<>(result);
    }

    private static String validateHeaderName(String raw, String fieldPath) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || name.length() > MAX_HEADER_NAME_LENGTH || !HTTP_TOKEN.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid header name in " + fieldPath + ": " + raw);
        }
        return name;
    }

    private static String validateQueryName(String raw, String fieldPath) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || name.length() > MAX_QUERY_KEY_LENGTH || containsCrlf(name)) {
            throw new IllegalArgumentException("Invalid query parameter name in " + fieldPath + ": " + raw);
        }
        return name;
    }

    private static boolean containsCrlf(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControlOrWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static ObjectNode toJsonNode(Spec spec) {
        ObjectNode root = MAPPER.createObjectNode();
        if (spec.path() != null) {
            root.put("path", spec.path());
        }
        if (!spec.setHeaders().isEmpty()) {
            ObjectNode headers = root.putObject("setHeaders");
            spec.setHeaders().forEach(headers::put);
        }
        if (!spec.removeHeaders().isEmpty()) {
            ArrayNode removed = root.putArray("removeHeaders");
            spec.removeHeaders().forEach(removed::add);
        }
        if (!spec.setQuery().isEmpty()) {
            ObjectNode query = root.putObject("setQuery");
            spec.setQuery().forEach(query::put);
        }
        if (!spec.removeQuery().isEmpty()) {
            ArrayNode removed = root.putArray("removeQuery");
            spec.removeQuery().forEach(removed::add);
        }
        return root;
    }

    private static Map<String, String> applyHeaders(
            Map<String, String> original,
            List<String> removeHeaders,
            Map<String, String> setHeaders) {
        Set<String> stripLower = new LinkedHashSet<>();
        for (String name : removeHeaders) {
            stripLower.add(name.toLowerCase(Locale.ROOT));
        }
        for (String name : setHeaders.keySet()) {
            stripLower.add(name.toLowerCase(Locale.ROOT));
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (original != null) {
            for (Map.Entry<String, String> entry : original.entrySet()) {
                if (entry.getKey() != null && !stripLower.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
        }
        merged.putAll(setHeaders);
        return merged;
    }

    private static String applyQuery(
            String originalQuery,
            List<String> removeQuery,
            Map<String, String> setQuery) {
        Set<String> strip = new LinkedHashSet<>(removeQuery);
        strip.addAll(setQuery.keySet());

        List<String> pairs = new ArrayList<>();
        if (originalQuery != null && !originalQuery.isEmpty()) {
            for (String part : originalQuery.split("&", -1)) {
                if (part.isEmpty()) {
                    continue;
                }
                int eq = part.indexOf('=');
                String rawKey = eq >= 0 ? part.substring(0, eq) : part;
                String decodedKey = decodeQueryComponent(rawKey);
                if (!strip.contains(decodedKey)) {
                    pairs.add(part);
                }
            }
        }
        for (Map.Entry<String, String> entry : setQuery.entrySet()) {
            pairs.add(encodeQueryComponent(entry.getKey()) + "=" + encodeQueryComponent(entry.getValue()));
        }
        return pairs.isEmpty() ? null : String.join("&", pairs);
    }

    private static String decodeQueryComponent(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidEncoding) {
            return raw;
        }
    }

    private static String encodeQueryComponent(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
