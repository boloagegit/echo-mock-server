package com.echo.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;

/** One server observation across worker handoffs, deferred responses and connection closure on Undertow. */
final class NativeHttpObservation {
    private static final AttachmentKey<MockHttpObservation> KEY = AttachmentKey.create(MockHttpObservation.class);

    private NativeHttpObservation() { }

    static MockHttpObservation start(HttpServerExchange exchange, ObservationRegistry registry) {
        var result = MockHttpObservation.start(new Context(exchange), registry);
        exchange.putAttachment(KEY, result);
        return result;
    }

    static Observation.Scope scope(HttpServerExchange exchange) {
        MockHttpObservation value = exchange.getAttachment(KEY);
        return value == null ? Observation.NOOP.openScope() : value.openScope();
    }

    static void error(HttpServerExchange exchange, Throwable error) {
        MockHttpObservation value = exchange.getAttachment(KEY);
        if (value != null) value.error(error);
    }

    private static final class Context extends MockHttpObservation.Context<HttpServerExchange> {
        private final HttpServerExchange exchange;

        Context(HttpServerExchange exchange) {
            super(exchange, (carrier, key) -> carrier.getRequestHeaders().getFirst(key));
            this.exchange = exchange;
        }

        @Override
        String method() { return exchange.getRequestMethod().toString(); }

        @Override
        String url() { return exchange.getRequestURL(); }

        @Override
        int status() { return exchange.getStatusCode(); }

        @Override
        boolean responseStarted() { return exchange.isResponseStarted(); }
    }
}
