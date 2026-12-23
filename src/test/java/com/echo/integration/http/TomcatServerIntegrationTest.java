package com.echo.integration.http;

import com.echo.integration.base.BaseIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.catalina.core.StandardWrapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.ResourceAccessException;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Mock behavior that must survive the change from Undertow to Tomcat, on the fast path and through Spring MVC. */
@TestPropertySource(properties = {"echo.http.server=tomcat", "echo.http.transport=native",
        "server.undertow.max-http-post-size=65536", "echo.http.native.max-body-bytes=65536"})
class TomcatServerIntegrationTest extends BaseIntegrationTest {
    @Autowired ServletWebServerApplicationContext context;
    @Autowired MeterRegistry meters;

    @Test
    void ordinaryRequestsUseTheFastPathAndProxiedOnesUseSpringMvc() {
        createHttpRule("/ordinary", "GET", "ok");
        assertThat(context.getWebServer()).isInstanceOf(TomcatWebServer.class);
        double before = fastPathRequests();
        assertThat(exchange("/ordinary", null, false).getBody()).isEqualTo("ok");
        assertThat(fastPathRequests()).isEqualTo(before + 1);
        assertThat(exchange("/ordinary", null, true).getBody()).isEqualTo("ok");
        assertThat(fastPathRequests()).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionResetSendsNoResponse(boolean throughMvc) throws Exception {
        for (long delay : new long[]{0, 50}) {
            var rule = createHttpRule("/reset" + delay, "GET", "never sent", null, 200, null, null, null, null,
                    delay, null, null);
            rule.setFaultType("CONNECTION_RESET");
            assertThat(adminClient().exchange("/api/admin/rules/" + rule.getId(), HttpMethod.PUT,
                    new HttpEntity<>(rule), String.class).getStatusCode().is2xxSuccessful()).isTrue();
            try (var socket = new Socket(InetAddress.getLoopbackAddress(), context.getWebServer().getPort())) {
                socket.setSoTimeout(3000);
                socket.getOutputStream().write(("GET /mock/reset" + delay + " HTTP/1.1\r\nHost: localhost\r\n"
                        + (throughMvc ? "X-Forwarded-For: 192.0.2.1\r\n" : "") + "\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                try {
                    assertThat(socket.getInputStream().read()).isEqualTo(-1);
                } catch (java.net.SocketException reset) {
                    // Both FIN and RST are valid transport closure.
                }
            }
        }
    }

    @Test
    void metricsDescribeImmediateDelayedAndDroppedReplies() {
        createHttpRule("/measured", "GET", "ok", null, 218, null, null, null, null, 0L, null, null);
        createHttpRule("/measured-late", "GET", "ok", null, 219, null, null, null, null, 30L, null, null);
        var dropped = createHttpRule("/measured-drop", "DELETE", "never sent");
        dropped.setFaultType("CONNECTION_RESET");
        assertThat(adminClient().exchange("/api/admin/rules/" + dropped.getId(), HttpMethod.PUT,
                new HttpEntity<>(dropped), String.class).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(exchange("/measured", null, false).getStatusCode().value()).isEqualTo(218);
        assertThat(exchange("/measured-late", null, false).getStatusCode().value()).isEqualTo(219);
        assertThatThrownBy(() -> restTemplate.exchange("/mock/measured-drop", HttpMethod.DELETE, null, String.class))
                .isInstanceOf(ResourceAccessException.class);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(observed("GET", "218", "SUCCESS", "none")).isEqualTo(1);
            assertThat(observed("GET", "219", "SUCCESS", "none")).isEqualTo(1);
            assertThat(observed("DELETE", "UNKNOWN", "UNKNOWN", "IOException")).isPositive();
        });
    }

    private long observed(String method, String status, String outcome, String exception) {
        return meters.find("http.server.requests").tags("uri", "/mock/**", "method", method, "status", status,
                "outcome", outcome, "exception", exception).timers().stream().mapToLong(Timer::count).sum();
    }

    @Test
    void gracefulShutdownCanSeeAnUploadInProgress() throws Exception {
        createHttpRule("/uploading", "POST", "done");
        exchange("/uploading", "warm up", false);
        var host = ((TomcatWebServer) context.getWebServer()).getTomcat().getHost();
        var servlet = (StandardWrapper) host.findChildren()[0].findChild("dispatcherServlet");
        await().atMost(Duration.ofSeconds(3)).until(() -> servlet.getCountAllocated() == 0);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), context.getWebServer().getPort())) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("POST /mock/uploading HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Length: 4\r\nConnection: close\r\n\r\nab").getBytes(StandardCharsets.US_ASCII));
            await().atMost(Duration.ofSeconds(3)).until(() -> servlet.getCountAllocated() == 1);
            socket.getOutputStream().write("cd".getBytes(StandardCharsets.US_ASCII));
            assertThat(new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII)).endsWith("done");
        }
        await().atMost(Duration.ofSeconds(3)).until(() -> servlet.getCountAllocated() == 0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bodiesAboveTheServerWideLimitAreRefused(boolean throughMvc) {
        createHttpRule("/limit", "POST", "accepted");
        assertThat(exchange("/limit", "x".repeat(65536), throughMvc).getBody()).isEqualTo("accepted");
        assertThat(exchange("/limit", "x".repeat(65537), throughMvc).getStatusCode().value()).isEqualTo(413);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void chunkedBodiesAboveTheServerWideLimitAreRefused(boolean throughMvc) throws Exception {
        createHttpRule("/chunked", "POST", "accepted");
        assertThat(chunked("/chunked", 65536, throughMvc)).startsWith("HTTP/1.1 200").endsWith("accepted");
        assertThat(chunked("/chunked", 65537, throughMvc)).startsWith("HTTP/1.1 413");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void templatesFindHeadersAsTheClientWroteThem(boolean throughMvc) {
        createHttpRule("/header", "GET", "{{request.headers.X-Customer}}");
        assertThat(exchange("/header", null, throughMvc).getBody()).isEqualTo("Ada");
    }

    @Test
    void encodedSlashIsJudgedByTheSecurityFirewall() throws Exception {
        assertThat(raw("GET /mock/a%2Fb HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"))
                .startsWith("HTTP/1.1 401");
    }

    @ParameterizedTest
    @CsvSource({"echo_mock,", "echo_mock:8080,", "echo_mock,192.0.2.1", "my_echo.local_net:8080,192.0.2.1"})
    void containerNamesWithUnderscoresAreAccepted(String host, String forwardedFor) throws Exception {
        createHttpRule("/named", "GET", "{{request.headers.Host}}");
        assertThat(raw("GET /mock/named HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n"
                + (forwardedFor == null ? "" : "X-Forwarded-For: " + forwardedFor + "\r\n") + "\r\n"))
                .startsWith("HTTP/1.1 200").endsWith(host);
    }

    @ParameterizedTest
    @ValueSource(strings = {"echo_mock/path", "echo_mock:80a", "user@echo_mock", "echo mock_1"})
    void otherInvalidHostsAreStillRefused(String host) throws Exception {
        assertThat(raw("GET /mock/named HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n"))
                .startsWith("HTTP/1.1 400");
    }

    private ResponseEntity<String> exchange(String path, String body, boolean throughMvc) {
        var headers = new HttpHeaders();
        headers.set("X-Customer", "Ada");
        if (body != null) headers.setContentType(MediaType.TEXT_PLAIN);
        if (throughMvc) headers.set("X-Forwarded-For", "192.0.2.1");
        return restTemplate.exchange("/mock" + path, body == null ? HttpMethod.GET : HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    private String chunked(String path, int bytes, boolean throughMvc) throws Exception {
        byte[] body = new byte[bytes];
        Arrays.fill(body, (byte) 'x');
        return raw("POST /mock" + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + "Content-Type: text/plain\r\nTransfer-Encoding: chunked\r\n"
                + (throughMvc ? "X-Forwarded-For: 192.0.2.1\r\n" : "") + "\r\n" + Integer.toHexString(bytes) + "\r\n"
                + new String(body, StandardCharsets.US_ASCII) + "\r\n0\r\n\r\n");
    }

    private String raw(String request) throws Exception {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), context.getWebServer().getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private double fastPathRequests() {
        var counter = meters.find("echo.http.native.requests").tag("mode", "native").counter();
        return counter == null ? 0 : counter.count();
    }
}
