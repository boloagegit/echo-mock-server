package com.echo.integration.http;

import com.echo.integration.base.BaseIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Live-port coverage for bulk reads, including fragmented unknown-length uploads. */
@TestPropertySource(properties = {
        "echo.http.transport=native", "echo.http.request-timeout-ms=5000",
        "echo.http.native.max-body-bytes=131072", "echo.http.native.max-buffered-bytes=1048576"
})
@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
@org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
class NativeHttpBodyIntegrationTest extends BaseIntegrationTest {
    private static final int LIMIT = 131072;
    @LocalServerPort int port;
    @Autowired MeterRegistry meters;

    static Stream<org.junit.jupiter.params.provider.Arguments> encodings() {
        return Stream.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE)
                .flatMap(charset -> Stream.of(false, true)
                        .map(chunked -> org.junit.jupiter.params.provider.Arguments.of(charset, chunked)));
    }

    @ParameterizedTest
    @MethodSource("encodings")
    void largeFragmentedBodyRetainsEveryCharacter(Charset charset, boolean chunked) throws Exception {
        createHttpRule("/bulk-body", "POST", "{{{request.body}}}");
        String expected = "中文🙂é".repeat(7000);
        byte[] encoded = expected.getBytes(charset);
        assertThat(encoded.length).isBetween(65536, LIMIT);
        double before = nativeRequests();
        var response = send(encoded, charset, chunked);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(expected);
        assertThat(nativeRequests()).isEqualTo(before + 1);
        assertReleased();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactLimitSucceedsAndCumulativeOverflowRejectsThenRecovers(boolean chunked) throws Exception {
        createHttpRule("/bulk-body", "POST", "accepted");
        byte[] atLimit = "x".repeat(LIMIT).getBytes(StandardCharsets.UTF_8);
        assertThat(send(atLimit, StandardCharsets.UTF_8, chunked).statusCode()).isEqualTo(200);
        assertReleased();
        int rejected = chunked
                ? send(java.util.Arrays.copyOf(atLimit, LIMIT + 1), StandardCharsets.UTF_8, true).statusCode()
                : rejectDeclaredOversize();
        assertThat(rejected).isEqualTo(413);
        assertReleased();
        assertThat(send(new byte[]{'x'}, StandardCharsets.UTF_8, false).body()).isEqualTo("accepted");
        assertReleased();
    }

    @Test
    void emptyUnknownLengthUploadPreservesEmptyBody() throws Exception {
        createHttpRule("/bulk-body", "POST", "{{{request.body}}}");
        var response = send(new byte[0], StandardCharsets.UTF_8, true);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertReleased();
    }

    private HttpResponse<String> send(byte[] encoded, Charset charset, boolean chunked) throws Exception {
        var publisher = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(encoded) {
            @Override public synchronized int read(byte[] bytes, int offset, int length) {
                // Force many publisher chunks, including splits inside UTF-8/UTF-16 characters.
                return super.read(bytes, offset, Math.min(length, 257));
            }
        }) : HttpRequest.BodyPublishers.ofByteArray(encoded);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mock/bulk-body"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "text/plain;charset=" + charset.name())
                .POST(publisher).build();
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
    }

    private int rejectDeclaredOversize() throws Exception {
        // The declared size alone must trigger rejection, without waiting for body bytes.
        // Sending headers only also avoids a client's write racing the server's deliberate
        // connection close. The unknown-length case above uploads the actual oversized body.
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3_000);
            socket.setSoTimeout(10_000);
            String headers = "POST /mock/bulk-body HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: text/plain;charset=UTF-8\r\nContent-Length: " + (LIMIT + 1) + "\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String status = input.readLine();
            assertThat(status).startsWith("HTTP/1.1 ");
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    private double nativeRequests() {
        var counter = meters.find("echo.http.native.requests").tag("mode", "native").counter();
        return counter == null ? 0 : counter.count();
    }

    private void assertReleased() {
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            for (String name : new String[]{"echo.http.native.active", "echo.http.native.buffered.bytes", "echo.http.native.queued"}) {
                assertThat(meters.find(name).gauge().value()).as(name).isZero();
            }
        });
    }
}
