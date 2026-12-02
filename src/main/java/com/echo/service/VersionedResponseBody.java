package com.echo.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Version and content are read in the same database statement.
 * Lazily caches immutable UTF-8 encoded bytes and detected default Content-Type for bounded bodies
 * so static/non-template HTTP responses avoid per-request {@code String.getBytes(UTF_8)} allocations.
 */
public final class VersionedResponseBody {

    /** Maximum character length eligible for cached single-pass UTF-8 bytes (matches NativeMockHttpHandler streaming threshold). */
    public static final int MAX_CACHED_UTF8_CHARS = 256 * 1024;

    private final String incarnation;
    private final Long version;
    private final String body;

    private volatile byte[] utf8Bytes;
    private volatile String defaultContentType;
    private volatile Boolean hasTemplate;

    public VersionedResponseBody(String incarnation, Long version, String body) {
        this.incarnation = incarnation;
        this.version = version;
        this.body = body;
    }

    /** Returns true if the response body contains Handlebars template syntax. */
    public boolean hasTemplate() {
        Boolean cached = hasTemplate;
        if (cached == null) {
            cached = body != null && body.contains("{{");
            hasTemplate = cached;
        }
        return cached;
    }

    public String incarnation() {
        return incarnation;
    }

    public Long version() {
        return version;
    }

    public String body() {
        return body;
    }

    public boolean matches(ResponseRevision expected) {
        return expected != null
                && expected.known()
                && Objects.equals(incarnation, expected.incarnation())
                && Objects.equals(version, expected.version());
    }

    /**
     * Returns a read-only {@link ByteBuffer} view over lazily cached UTF-8 bytes when the body
     * is within {@link #MAX_CACHED_UTF8_CHARS}, or {@code null} when the body should stream.
     */
    public ByteBuffer utf8ReadOnlyBuffer() {
        String value = body == null ? "" : body;
        if (value.length() > MAX_CACHED_UTF8_CHARS) {
            return null;
        }
        byte[] bytes = utf8Bytes;
        if (bytes == null) {
            bytes = value.getBytes(StandardCharsets.UTF_8);
            utf8Bytes = bytes;
        }
        return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    /** Lazily detects the default HTTP Content-Type matching NativeMockHttpHandler semantics. */
    public String defaultContentType() {
        String ct = defaultContentType;
        if (ct == null) {
            String value = body == null ? "" : body;
            int first = 0;
            while (first < value.length() && value.charAt(first) <= ' ') {
                first++;
            }
            char c = first == value.length() ? 0 : value.charAt(first);
            ct = (c == '{' || c == '[') ? "application/json"
                    : (c == '<' ? "application/xml;charset=UTF-8" : "text/plain;charset=UTF-8");
            defaultContentType = ct;
        }
        return ct;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VersionedResponseBody other)) return false;
        return Objects.equals(incarnation, other.incarnation)
                && Objects.equals(version, other.version)
                && Objects.equals(body, other.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(incarnation, version, body);
    }

    @Override
    public String toString() {
        return "VersionedResponseBody[incarnation=" + incarnation + ", version=" + version + ", body=" + body + "]";
    }
}
