package com.echo.config;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationConvention;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.Propagator;
import io.micrometer.observation.transport.RequestReplyReceiverContext;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** The standard {@code http.server.requests} observation of one request on the fast mock path, for either server. */
final class MockHttpObservation {
    private static final Convention CONVENTION = new Convention();
    private final Context<?> context;
    private final Observation observation;
    private final AtomicBoolean stopped = new AtomicBoolean();

    private MockHttpObservation(Context<?> context, ObservationRegistry registry) {
        this.context = context;
        observation = Observation.createNotStarted(CONVENTION, () -> context, registry).start();
    }

    static MockHttpObservation start(Context<?> context, ObservationRegistry registry) {
        return new MockHttpObservation(context, registry);
    }

    Observation.Scope openScope() { return observation.openScope(); }

    void error(Throwable error) {
        if (!stopped.get()) observation.error(error);
    }

    void stop(boolean disconnected) {
        if (!stopped.compareAndSet(false, true)) return;
        if (disconnected) {
            if (context.getError() == null) observation.error(new IOException("HTTP connection closed before completion"));
            if (!context.responseStarted()) context.responseUnavailable = true;
        }
        observation.stop();
    }

    /** ReceiverContext lets standard Micrometer tracing handlers extract the incoming parent. */
    abstract static class Context<X> extends RequestReplyReceiverContext<X, X> {
        private boolean responseUnavailable;

        Context(X exchange, Propagator.Getter<X> headers) {
            super(headers);
            setCarrier(exchange);
            setResponse(exchange);
        }

        abstract String method();

        abstract String url();

        abstract int status();

        abstract boolean responseStarted();
    }

    private static final class Convention implements ObservationConvention<Context<?>> {
        private static final int STATUSES = 600;
        /** Immutable tags of requests without an error, by method and status. The fast path allows few methods. */
        private final Map<String, AtomicReferenceArray<KeyValues>> tags = new ConcurrentHashMap<>();

        @Override
        public boolean supportsContext(Observation.Context context) { return context instanceof Context; }

        @Override
        public String getName() { return "http.server.requests"; }

        @Override
        public String getContextualName(Context<?> context) {
            return "http " + context.method().toLowerCase(Locale.ROOT) + " /mock/**";
        }

        @Override
        public KeyValues getLowCardinalityKeyValues(Context<?> context) {
            int status = context.responseUnavailable ? 0 : context.status();
            Throwable error = context.getError();
            if (error != null || status < 0 || status >= STATUSES) {
                return keyValues(context.method(), status, error == null ? "none" : error.getClass().getSimpleName());
            }
            // Asked for twice per request. Sorting the same few tags again is a noticeable part of a small response.
            var known = tags.computeIfAbsent(context.method(), method -> new AtomicReferenceArray<>(STATUSES));
            KeyValues result = known.get(status);
            if (result == null) {
                result = keyValues(context.method(), status, "none");
                known.set(status, result);
            }
            return result;
        }

        private static KeyValues keyValues(String method, int status, String exception) {
            return KeyValues.of("method", method,
                    "uri", "/mock/**", "status", status == 0 ? "UNKNOWN" : Integer.toString(status),
                    "exception", exception,
                    "outcome", switch (status / 100) {
                        case 1 -> "INFORMATIONAL";
                        case 2 -> "SUCCESS";
                        case 3 -> "REDIRECTION";
                        case 4 -> "CLIENT_ERROR";
                        case 5 -> "SERVER_ERROR";
                        default -> "UNKNOWN";
                    });
        }

        @Override
        public KeyValues getHighCardinalityKeyValues(Context<?> context) {
            // As in Spring MVC, queries and bodies are not added to HTTP observation tags.
            return KeyValues.of("http.url", context.url());
        }
    }
}
