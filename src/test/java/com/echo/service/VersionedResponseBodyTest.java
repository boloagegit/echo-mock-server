package com.echo.service;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VersionedResponseBodyTest {

    @Test
    void utf8ReadOnlyBufferEncodesUtf8AndMultibyteTextAndRemainsReadOnly() {
        String body = "{\"msg\":\"繁體中文測試 🚀\"}";
        VersionedResponseBody v = new VersionedResponseBody("inc-1", 1L, body);

        ByteBuffer first = v.utf8ReadOnlyBuffer();
        ByteBuffer second = v.utf8ReadOnlyBuffer();

        assertThat(first).isNotNull();
        assertThat(first.isReadOnly()).isTrue();
        assertThat(second).isNotNull();
        assertThat(first).isNotSameAs(second);

        byte[] decoded = new byte[first.remaining()];
        first.get(decoded);
        assertThat(new String(decoded, StandardCharsets.UTF_8)).isEqualTo(body);
        assertThat(second.remaining()).isEqualTo(decoded.length);
        assertThatThrownBy(first::array).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void utf8ReadOnlyBufferReturnsNullAboveStreamingThreshold() {
        String huge = "a".repeat(VersionedResponseBody.MAX_CACHED_UTF8_CHARS + 1);
        VersionedResponseBody v = new VersionedResponseBody("inc-2", 0L, huge);
        assertThat(v.utf8ReadOnlyBuffer()).isNull();
    }

    @Test
    void detectsDefaultContentTypeAndTemplateSyntax() {
        assertThat(new VersionedResponseBody("i", 0L, "  {\"a\":1}").defaultContentType())
                .isEqualTo("application/json");
        assertThat(new VersionedResponseBody("i", 0L, "\n<ok/>").defaultContentType())
                .isEqualTo("application/xml;charset=UTF-8");
        assertThat(new VersionedResponseBody("i", 0L, "hello").defaultContentType())
                .isEqualTo("text/plain;charset=UTF-8");

        assertThat(new VersionedResponseBody("i", 0L, "{\"id\":1}").hasTemplate()).isFalse();
        assertThat(new VersionedResponseBody("i", 0L, "{\"id\":\"{{request.query.id}}\"}").hasTemplate()).isTrue();
    }
}
