package com.echo.config;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MockHttpObservationTest {
    private final List<KeyValues> stopped = new ArrayList<>();
    private final ObservationRegistry registry = ObservationRegistry.create();

    MockHttpObservationTest() {
        registry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) { return true; }

            @Override
            public void onStop(Observation.Context context) { stopped.add(context.getLowCardinalityKeyValues()); }
        });
    }

    @ParameterizedTest
    @CsvSource({"GET,200,SUCCESS", "POST,200,SUCCESS", "GET,304,REDIRECTION", "GET,404,CLIENT_ERROR",
            "GET,599,SERVER_ERROR", "GET,600,UNKNOWN", "GET,999,UNKNOWN", "GET,103,INFORMATIONAL"})
    void repeatedRequestsKeepTheirOwnTags(String method, int status, String outcome) {
        for (int i = 0; i < 2; i++) {
            MockHttpObservation.start(new Exchange(method, status, true), registry).stop(false);
            MockHttpObservation.start(new Exchange("PUT", 201, true), registry).stop(false);
        }
        assertThat(stopped).hasSize(4);
        assertThat(stopped.get(2)).isEqualTo(tags(method, Integer.toString(status), outcome, "none"));
        assertThat(stopped.get(3)).isEqualTo(tags("PUT", "201", "SUCCESS", "none"));
    }

    @Test
    void failuresAndDroppedConnectionsAreNotMistakenForEarlierSuccesses() {
        MockHttpObservation.start(new Exchange("GET", 200, true), registry).stop(false);
        var failed = MockHttpObservation.start(new Exchange("GET", 200, true), registry);
        failed.error(new IllegalStateException());
        failed.stop(false);
        MockHttpObservation.start(new Exchange("GET", 200, false), registry).stop(true);
        MockHttpObservation.start(new Exchange("GET", 200, true), registry).stop(true);
        assertThat(stopped).containsExactly(tags("GET", "200", "SUCCESS", "none"),
                tags("GET", "200", "SUCCESS", "IllegalStateException"),
                tags("GET", "UNKNOWN", "UNKNOWN", "IOException"),
                tags("GET", "200", "SUCCESS", "IOException"));
    }

    private static KeyValues tags(String method, String status, String outcome, String exception) {
        return KeyValues.of("method", method, "uri", "/mock/**", "status", status, "outcome", outcome,
                "exception", exception);
    }

    private static final class Exchange extends MockHttpObservation.Context<Object> {
        private final String method;
        private final int status;
        private final boolean responseStarted;

        Exchange(String method, int status, boolean responseStarted) {
            super(new Object(), (carrier, key) -> null);
            this.method = method;
            this.status = status;
            this.responseStarted = responseStarted;
        }

        @Override
        String method() { return method; }

        @Override
        String url() { return "/mock/x"; }

        @Override
        int status() { return status; }

        @Override
        boolean responseStarted() { return responseStarted; }
    }
}
