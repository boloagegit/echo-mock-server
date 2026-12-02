package com.echo.service;

import com.echo.entity.Protocol;
import com.echo.pipeline.MockRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpForwardOverridesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void normalizesEmptyObjectToNull() throws Exception {
        assertThat(HttpForwardOverrides.toStored(MAPPER.readTree("{}"))).isNull();
        assertThat(HttpForwardOverrides.toStored(MAPPER.readTree("{\"path\":\"   \",\"setHeaders\":{},\"removeHeaders\":[]}"))).isNull();
    }

    @Test
    void appliesPathHeadersAndQueryOverrides() throws Exception {
        String stored = HttpForwardOverrides.toStored(MAPPER.readTree("""
                {
                  "path": "/v2/orders",
                  "setHeaders": { "X-Env": "UAT", "X-Custom": "new-value" },
                  "removeHeaders": ["x-debug-token"],
                  "setQuery": { "source": "echo proxy", "env": "uat" },
                  "removeQuery": ["mock"]
                }
                """));

        MockRequest original = MockRequest.builder()
                .protocol(Protocol.HTTP)
                .method("GET")
                .path("/v1/orders")
                .queryString("mock=1&keep=yes&env=dev")
                .headers(Map.of(
                        "X-Debug-Token", "secret",
                        "x-custom", "old-value",
                        "X-Keep", "stay"))
                .targetHost("api.example")
                .build();

        MockRequest overridden = HttpForwardOverrides.apply(original, stored);

        assertThat(overridden.getPath()).isEqualTo("/v2/orders");
        assertThat(overridden.getHeaders())
                .containsEntry("X-Keep", "stay")
                .containsEntry("X-Env", "UAT")
                .containsEntry("X-Custom", "new-value")
                .doesNotContainKeys("X-Debug-Token", "x-debug-token", "x-custom");
        assertThat(overridden.getQueryString())
                .isEqualTo("keep=yes&source=echo%20proxy&env=uat");
    }

    @Test
    void rejectsBlockedHeadersAndInvalidPaths() {
        assertThatThrownBy(() -> HttpForwardOverrides.toStored(MAPPER.readTree("{\"path\":\"v2/orders\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("start with '/'");

        assertThatThrownBy(() -> HttpForwardOverrides.toStored(MAPPER.readTree("{\"path\":\"/v2/../secret\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'..'");

        assertThatThrownBy(() -> HttpForwardOverrides.toStored(MAPPER.readTree("{\"path\":\"/v2/orders?foo=1\"}")))
                .isInstanceOf(IllegalArgumentException.class);

        for (String blocked : new String[]{"Host", "Content-Length", "Transfer-Encoding", "Connection", "X-Original-Host"}) {
            assertThatThrownBy(() -> HttpForwardOverrides.toStored(
                    MAPPER.readTree("{\"setHeaders\":{\"" + blocked + "\":\"bad\"}}")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("restricted header");
        }

        assertThatThrownBy(() -> HttpForwardOverrides.toStored(MAPPER.readTree("{\"unknownField\":true}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown forwardOverrides field");
    }
}
