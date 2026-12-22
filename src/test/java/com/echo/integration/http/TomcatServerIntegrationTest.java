package com.echo.integration.http;

import com.echo.integration.base.BaseIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** Mock behavior that the opt-in Tomcat server must share with Undertow, on the fast path and through Spring MVC. */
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
