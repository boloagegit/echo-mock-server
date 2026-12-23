package com.echo.config;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** Exercises the real HTTP parser without a proxy or servlet mock. */
class TomcatHeaderSecurityTest {
    private Tomcat server;
    private int port;
    private final AtomicInteger handled = new AtomicInteger();
    @BeforeEach void start(@TempDir Path directory) throws Exception {
        server = new Tomcat();
        server.setBaseDir(directory.toString());
        server.setPort(0);
        server.getConnector().setProperty("address", "127.0.0.1");
        var context = server.addContext("", null);
        Tomcat.addServlet(context, "ok", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
                handled.incrementAndGet();
                response.getOutputStream().write("ok".getBytes(StandardCharsets.US_ASCII));
            }
        });
        context.addServletMappingDecoded("/", "ok");
        server.start();
        port = server.getConnector().getLocalPort();
    }
    @AfterEach void stop() throws Exception {
        if (server == null) return;
        server.stop();
        server.destroy();
    }
    @Test void normalRequestStillWorks() throws Exception {
        assertThat(send("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"))
                .startsWith("HTTP/1.1 200").endsWith("ok");
        assertThat(handled.get()).isEqualTo(1);
    }
    @Test void leadingWhitespaceOnFirstHeaderIsRejected() throws Exception {
        String response = send("GET / HTTP/1.1\r\n Host: localhost\r\nConnection: close\r\n\r\n");
        assertThat(handled.get()).isZero();
        assertThat(response).doesNotStartWith("HTTP/1.1 200");
    }
    @Test void spacesInHeaderNamesAreRejected() throws Exception {
        String response = send("GET / HTTP/1.1\r\nHost: localhost\r\nX-Audit Bad: x\r\nConnection: close\r\n\r\n");
        assertThat(handled.get()).isZero();
        assertThat(response).doesNotStartWith("HTTP/1.1 200");
    }
    @Test void carriageReturnOnlyHeaderTerminatorIsRejected() throws Exception {
        String response = send("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nX-Audit: x\r\r\r");
        assertThat(handled.get()).isZero();
        assertThat(response).doesNotStartWith("HTTP/1.1 200");
    }
    private String send(String request) throws Exception {
        try (Socket socket = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            // A header block that never ends is not a request; without this the server would wait for the rest.
            socket.shutdownOutput();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        }
    }
}
