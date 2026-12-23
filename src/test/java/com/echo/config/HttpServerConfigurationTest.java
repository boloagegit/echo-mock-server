package com.echo.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpServerConfigurationTest {
    @ParameterizedTest
    @ValueSource(strings = {"tomcat", "undertow"})
    void tomcatAndTheEarlierUndertowSettingStart(String server) {
        assertThatCode(() -> new HttpServerConfiguration(server)).doesNotThrowAnyException();
    }

    @Test
    void anUnknownServerStopsTheStartupInsteadOfFallingBack() {
        assertThatThrownBy(() -> new HttpServerConfiguration("jetty"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be tomcat");
    }
}
