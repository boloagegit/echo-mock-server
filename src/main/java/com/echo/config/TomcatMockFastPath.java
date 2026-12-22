package com.echo.config;

import com.echo.diagnostics.TransactionDiagnostics;
import com.echo.diagnostics.TransactionDiagnostics.Trace;
import com.echo.entity.Protocol;
import com.echo.pipeline.HttpMockPipeline;
import com.echo.pipeline.MockRequest;
import com.echo.pipeline.MockResponse;
import com.echo.pipeline.PipelineResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.Servlet;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Wrapper;
import org.apache.catalina.connector.CoyoteOutputStream;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.function.SingletonSupplier;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The fast mock path when Echo runs on Tomcat: ordinary mock requests go straight to the pipeline, ahead of
 * the Servlet filters, Spring Security and MVC. It is a valve because the filter chain and the layers around it
 * cost more than serving a small mock response. Eligibility, limits and error answers match {@link NativeMockHttpHandler}.
 *
 * <p>Differences that come from Tomcat: uploads and response writes use blocking I/O on a Tomcat or worker
 * thread, and a client that disconnects while a delayed or forwarded reply is pending is noticed only when
 * the reply is written or the deadline passes.</p>
 */
final class TomcatMockFastPath extends ValveBase {
    private static final Logger LOG = LoggerFactory.getLogger(TomcatMockFastPath.class);
    private static final int READ_WINDOW = 64 * 1024;
    private static final int WRITE_SLICE = 256 * 1024;
    private static final int STREAM_THRESHOLD_CHARS = 256 * 1024;

    private final SingletonSupplier<Services> services;
    private final SingletonSupplier<NativeHttpCompatibility> compatibility;
    private final ScheduledExecutorService scheduler;
    private final NativeHttpResources resources;
    private final long timeoutNanos;
    private final boolean segmentedForwarding;

    private record Services(HttpMockPipeline pipeline, TransactionDiagnostics diagnostics,
                            ObservationRegistry observations, Counter requests) { }

    TomcatMockFastPath(ObjectProvider<HttpMockPipeline> pipelines, ObjectProvider<TransactionDiagnostics> diagnostics,
                       ObjectProvider<MeterRegistry> registries, ObjectProvider<ObservationRegistry> observations,
                       Supplier<NativeHttpCompatibility> compatibility,
                       ScheduledExecutorService scheduler, NativeHttpResources resources, long timeoutMs,
                       boolean segmentedForwarding) {
        super(true);
        this.compatibility = SingletonSupplier.of(compatibility);
        this.services = SingletonSupplier.of(() -> {
            MeterRegistry meters = registries.getObject();
            meters.gauge("echo.http.native.active", resources, NativeHttpResources::active);
            meters.gauge("echo.http.native.buffered.bytes", resources, NativeHttpResources::bufferedBytes);
            meters.gauge("echo.http.native.queued", resources.workers, executor -> executor.getQueue().size());
            return new Services(pipelines.getObject(), diagnostics.getObject(), observations.getObject(),
                    meters.counter("echo.http.native.requests", "mode", "native"));
        });
        this.scheduler = scheduler;
        this.resources = resources;
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        this.segmentedForwarding = segmentedForwarding;
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
        // An asynchronous request comes through here again when it is dispatched back to its servlet.
        Map<String, String> headers = request.isAsync() ? null : eligibleHeaders(request);
        Charset charset = headers == null ? null : MockFastPathRules.bodyCharset(request.getContentType());
        if (charset == null || !compatibility.obtain().supported()) {
            getNext().invoke(request, response);
            return;
        }
        // Graceful shutdown waits for the requests that are counted on the servlet.
        Wrapper wrapper = request.getWrapper();
        Servlet servlet = wrapper.allocate();
        try {
            serve(request, response, headers, charset);
        } finally {
            wrapper.deallocate(servlet);
        }
    }

    private void serve(Request request, Response response, Map<String, String> headers, Charset charset)
            throws IOException {
        Services current = services.obtain();
        var observation = MockHttpObservation.start(new ObservedRequest(request, response), current.observations());
        current.requests().increment();
        var lease = resources.acquire();
        var call = new Call(request, response.getResponse(), lease, () -> TomcatConnection.close(response), observation);
        boolean pending = false;
        try (var scope = observation.openScope()) {
            if (lease == null) {
                fail(call.response(), 503, "Native HTTP capacity exhausted");
                return;
            }
            pending = handle(call, headers, charset, current);
        } catch (IOException undelivered) {
            LOG.debug("HTTP reply was not delivered: {}", undelivered.getMessage());
            observation.error(undelivered);
            call.closeConnection();
        } catch (RuntimeException error) {
            observation.error(error);
            throw error;
        } finally {
            if (!pending) {
                if (lease != null) lease.close();
                observation.stop(false);
            }
        }
    }

    /** Tomcat reuses its own objects for later requests, so a late reply only sees the response wrapper it disables. */
    private record Call(Request request, HttpServletResponse response, NativeHttpResources.Lease lease,
                        Runnable closer, MockHttpObservation observation) {
        void closeConnection() {
            closer.run();
            observation.stop(true);
        }
    }

    private static final class ObservedRequest extends MockHttpObservation.Context<Request> {
        private final String method;
        private final String url;
        private final Response response;

        ObservedRequest(Request request, Response response) {
            super(request, Request::getHeader);
            this.method = request.getMethod();
            this.url = request.getRequestURI();
            this.response = response;
        }

        @Override
        String method() { return method; }

        @Override
        String url() { return url; }

        @Override
        int status() { return response.getStatus(); }

        @Override
        boolean responseStarted() { return response.isCommitted(); }
    }

    /** Returns true when the reply is still pending and an asynchronous callback now owns the lease. */
    private boolean handle(Call call, Map<String, String> headers, Charset charset, Services current)
            throws IOException {
        long deadline = System.nanoTime() + timeoutNanos;
        var lease = call.lease();
        var response = call.response();
        lease.deadline(() -> System.nanoTime() - deadline >= 0);
        long length = call.request().getContentLengthLong();
        if (length > resources.maxBodyBytes) {
            fail(response, 413, "Request body exceeds native HTTP limit");
            return false;
        }
        boolean hasBody = length > 0 || (length < 0 && call.request().getHeader("Transfer-Encoding") != null);
        // Same estimate as the Undertow path: read buffer, copy and UTF-16 decoding.
        if (hasBody && !lease.reserve(4L * (length < 0 ? resources.maxBodyBytes : length))) {
            fail(response, 503, "Native HTTP buffer capacity exhausted");
            return false;
        }
        String body = null;
        if (hasBody) {
            byte[] bytes;
            try {
                bytes = readBody(call, length);
            } catch (IOException stalledOrMalformed) {
                call.closeConnection();
                return false;
            }
            if (!lease.available()) {
                // The rest of the body may still arrive, so a reply could not be framed safely.
                call.closeConnection();
                return false;
            }
            if (bytes == null) {
                fail(response, 413, "Request body exceeds native HTTP limit");
                return false;
            }
            body = new String(bytes, charset);
        }
        Trace trace = current.diagnostics().begin("HTTP");
        CompletableFuture<PipelineResult> future;
        try (var work = lease.begin()) {
            future = current.pipeline().executeAsync(mockRequest(call, headers, body, trace)).toCompletableFuture();
            if (future.isDone() && !future.isCompletedExceptionally() && future.join().getDelayMs() <= 0) {
                if (!lease.available()) throw new CancellationException("HTTP request deadline exceeded");
                respond(call, future.join(), trace);
                return false;
            }
        } catch (CancellationException expired) {
            timedOut(call, trace);
            return false;
        } catch (RuntimeException error) {
            pipelineFailed(call, error, trace);
            return false;
        }
        AsyncContext async = call.request().startAsync(call.request().getRequest(), response);
        new PendingReply(call, async, future, trace).start(deadline - System.nanoTime());
        return true;
    }

    private MockRequest mockRequest(Call call, Map<String, String> headers, String body, Trace trace) {
        var request = call.request();
        String host = request.getHeader("X-Original-Host");
        var mock = MockRequest.builder().protocol(Protocol.HTTP)
                .method(request.getMethod()).path(request.getRequestURI().substring(5))
                .queryString(request.getQueryString() == null || request.getQueryString().isEmpty()
                        ? null : request.getQueryString())
                .headers(headers).body(body).targetHost(host == null || host.isBlank() ? "default" : host.trim())
                .clientIp(request.getRemoteAddr()).trace(trace)
                .responseBodyMemory(call.lease())
                .acceptsUtf8ForwardBody(segmentedForwarding)
                .workContext(call.lease()).build();
        if (trace.enabled()) {
            trace.event("RECEIVED", "method", mock.getMethod(), "path", mock.getPath());
        }
        return mock;
    }

    /** Request headers (first value of each) for an eligible request, otherwise null. */
    private static Map<String, String> eligibleHeaders(Request request) {
        if (!"HTTP/1.1".equals(request.getProtocol()) || !MockFastPathRules.isPlainMockPath(request.getRequestURI())
                || !MockFastPathRules.supportsMethod(request.getMethod())) return null;
        Map<String, String> headers = TomcatConnection.newHeaderMap();
        var names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (MockFastPathRules.isForwardedHeader(name) || name.equalsIgnoreCase("Upgrade")
                    || name.equalsIgnoreCase("Expect")) return null;
            boolean accept = name.equalsIgnoreCase("Accept");
            var values = request.getHeaders(name);
            while (values.hasMoreElements()) {
                String value = values.nextElement();
                if (!MockFastPathRules.isPrintableAscii(value)
                        || (accept && MockFastPathRules.needsSseNegotiation(value))) return null;
                headers.putIfAbsent(name, value);
            }
        }
        return headers;
    }

    /** The body, or null when it exceeds the limit. Grows with the received data, not with the declared length. */
    private byte[] readBody(Call call, long declared) throws IOException {
        int limit = declared < 0 ? resources.maxBodyBytes : (int) declared;
        var in = call.request().getInputStream();
        byte[] bytes = new byte[Math.min(limit, READ_WINDOW)];
        int size = 0;
        while (call.lease().available()) {
            if (size == bytes.length) {
                if (size == limit) {
                    if (declared >= 0 || in.read() < 0) return bytes;
                    return null;
                }
                bytes = Arrays.copyOf(bytes, (int) Math.min(limit, 2L * size));
            }
            int count = in.read(bytes, size, bytes.length - size);
            if (count < 0) {
                if (declared >= 0) throw new IOException("Request body ended early");
                return Arrays.copyOf(bytes, size);
            }
            size += count;
        }
        return null;
    }

    private void respond(Call call, PipelineResult result, Trace trace) throws IOException {
        if ("CONNECTION_RESET".equals(result.getFaultType())) {
            trace.end("FAULT_CONNECTION_RESET");
            call.closeConnection();
            return;
        }
        if (trace.enabled()) {
            trace.event("HTTP_RESULT_READY", "status", result.getResponse().getStatus());
        }
        trace.end("RESULT_READY_NOT_DELIVERY_CONFIRMATION");
        write(call, result.getResponse());
    }

    private static void timedOut(Call call, Trace trace) throws IOException {
        observeError(call, new TimeoutException("HTTP request deadline exceeded"));
        trace.end("HTTP_TIMEOUT");
        fail(call.response(), 504, "Request timeout");
    }

    private static void observeError(Call call, Throwable error) {
        call.observation().error(error);
    }

    private static void pipelineFailed(Call call, Throwable error, Trace trace) throws IOException {
        observeError(call, error);
        trace.failure("HTTP_PIPELINE_FAILED", error);
        trace.end("PIPELINE_FAILED");
        LOG.error("HTTP pipeline error: {}", error.getMessage(), error);
        fail(call.response(), 500, "Pipeline error");
    }

    /** Every limit is checked before the status line, so a refusal is still a complete response. */
    private void write(Call call, MockResponse mock) throws IOException {
        var response = call.response();
        var lease = call.lease();
        var segments = mock.getUtf8Body();
        if (segments != null) {
            if (segments.byteLength() > resources.maxBodyBytes || segments.characterLength() > resources.maxBodyBytes) {
                fail(response, 502, "Response body exceeds native HTTP limit");
            } else if (!lease.reserveResponseBody(segments.retainedBytes())) {
                fail(response, 503, "Native HTTP buffer capacity exhausted");
            } else {
                head(response, mock, MockFastPathRules.responseContentType(segments.firstSignificantCharacter()),
                        segments.byteLength());
                for (int i = 0; i < segments.segmentCount(); i++) {
                    write(call, segments.batch(i, 1)[0]);
                }
            }
            return;
        }
        ByteBuffer cached = mock.getCachedBody() == null ? null : mock.getCachedBody().utf8ReadOnlyBuffer();
        if (cached != null) {
            if (cached.remaining() > resources.maxBodyBytes) {
                fail(response, 502, "Response body exceeds native HTTP limit");
                return;
            }
            head(response, mock, mock.getCachedBody().defaultContentType(), cached.remaining());
            write(call, cached);
            return;
        }
        String value = mock.getBody() == null ? "" : mock.getBody();
        if (value.length() > resources.maxBodyBytes) {
            fail(response, 502, "Response body exceeds native HTTP limit");
            return;
        }
        int streaming = 0;
        if (value.length() > STREAM_THRESHOLD_CHARS) {
            streaming = Utf8ResponseBody.BUFFER_BYTES;
            if (!lease.reserveEncodedBody(streaming)) {
                fail(response, 503, "Native HTTP buffer capacity exhausted");
                return;
            }
            var encoder = new Utf8ResponseBody(value);
            if (!encoder.needsSinglePass()) {
                // No UTF-8 expansion: every UTF-16 unit is exactly one byte.
                head(response, mock, MockFastPathRules.responseContentType(value), value.length());
                do {
                    encoder.prepareBatch();
                    for (ByteBuffer buffer : encoder.batch()) write(call, buffer);
                } while (!encoder.finished());
                return;
            }
        }
        if (!lease.reserveEncodedBody(6L * value.length() + streaming)) {
            fail(response, 503, "Native HTTP buffer capacity exhausted");
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > resources.maxBodyBytes) {
            fail(response, 502, "Response body exceeds native HTTP limit");
            return;
        }
        lease.reserveEncodedBody(bytes.length);
        head(response, mock, MockFastPathRules.responseContentType(value), bytes.length);
        write(call, ByteBuffer.wrap(bytes));
    }

    /** Status and headers. Rule headers are added after the defaults, as on the other paths. */
    private static void head(HttpServletResponse response, MockResponse mock, String contentType, int length) {
        response.setStatus(mock.getStatus());
        response.setContentType(contentType);
        boolean framed = false;
        if (mock.getHeaders() != null) {
            for (var header : mock.getHeaders().entrySet()) {
                if (header.getKey().equalsIgnoreCase("Transfer-Encoding")) {
                    // Tomcat frames the body itself; without a length it uses chunked encoding.
                    framed = true;
                    continue;
                }
                framed |= header.getKey().equalsIgnoreCase("Content-Length");
                response.addHeader(header.getKey(), header.getValue());
            }
        }
        if (!framed) response.setContentLength(length);
    }

    /** Writes in slices, so that a client reading very slowly is also disconnected at the deadline. */
    private static void write(Call call, ByteBuffer buffer) throws IOException {
        var out = (CoyoteOutputStream) call.response().getOutputStream();
        for (int start = buffer.position(); start < buffer.limit(); start += WRITE_SLICE) {
            if (!call.lease().available()) {
                call.closeConnection();
                throw new SocketTimeoutException("Response was not read before the deadline");
            }
            ByteBuffer slice = buffer.slice(start, Math.min(WRITE_SLICE, buffer.limit() - start));
            out.write(slice);
        }
    }

    private static void fail(HttpServletResponse response, int status, String message) throws IOException {
        if (response.isCommitted()) return;
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    /** One delayed or forwarded reply. The first of result, failure and deadline answers; the rest are ignored. */
    private final class PendingReply implements AsyncListener {
        private final Call call;
        private final AsyncContext async;
        private final CompletableFuture<PipelineResult> future;
        private final Trace trace;
        private final AtomicBoolean terminal = new AtomicBoolean();
        private volatile Runnable queued;

        private interface Reply {
            void send() throws IOException;
        }

        private PendingReply(Call call, AsyncContext async, CompletableFuture<PipelineResult> future, Trace trace) {
            this.call = call;
            this.async = async;
            this.future = future;
            this.trace = trace;
        }

        @SuppressWarnings("FutureReturnValueIgnored")
        private void start(long remainingNanos) {
            // Tomcat's own timer could expire while the reply is being written; this one cannot interrupt it.
            async.setTimeout(0);
            async.addListener(this);
            cancelOnClose(scheduler.schedule(this::expire, Math.max(0, remainingNanos), TimeUnit.NANOSECONDS));
            call.lease().onClose(() -> {
                if (!future.isDone()) future.cancel(true);
                trace.end("HTTP_EXCHANGE_CLOSED");
            });
            future.whenComplete((result, error) -> {
                if (terminal.get()) return;
                if (error != null) {
                    answer(() -> pipelineFailed(call, error, trace));
                } else if (result.getDelayMs() > 0) {
                    cancelOnClose(scheduler.schedule(() -> answer(() -> respond(call, result, trace)),
                            result.getDelayMs(), TimeUnit.MILLISECONDS));
                } else {
                    answer(() -> respond(call, result, trace));
                }
            });
        }

        private void cancelOnClose(Future<?> task) {
            call.lease().onClose(() -> task.cancel(false));
        }

        /** Runs on the timer thread: busy workers must not delay the timeout, and this reply is tiny. */
        private void expire() {
            send(() -> timedOut(call, trace));
            Runnable unsent = queued;
            if (unsent != null) resources.workers.remove(unsent);
        }

        /** Writing blocks on slow clients, so it never runs on a timer or an outbound I/O thread. */
        private void answer(Reply reply) {
            Runnable task = () -> send(reply);
            queued = task;
            try {
                resources.workers.execute(task);
            } catch (RejectedExecutionException rejected) {
                send(() -> fail(call.response(), 503, "Native HTTP worker capacity exhausted"));
            }
        }

        private void send(Reply reply) {
            if (!terminal.compareAndSet(false, true)) return;
            try {
                reply.send();
            } catch (IOException | RuntimeException disconnected) {
                LOG.debug("HTTP reply was not delivered: {}", disconnected.getMessage());
            } finally {
                complete();
            }
        }

        private void complete() {
            try {
                async.complete();
            } catch (IllegalStateException alreadyClosed) {
                // Tomcat ended the exchange first, for example after a connection reset.
                call.lease().close();
                call.observation().stop(true);
            }
        }

        @Override
        public void onComplete(AsyncEvent event) {
            call.lease().close();
            call.observation().stop(false);
        }

        @Override
        public void onError(AsyncEvent event) {
            if (terminal.compareAndSet(false, true)) complete();
        }

        @Override
        public void onTimeout(AsyncEvent event) { }

        @Override
        public void onStartAsync(AsyncEvent event) { }
    }
}
