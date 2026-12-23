package com.echo.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.apache.coyote.http2.Http2Protocol;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnThreading;
import org.springframework.boot.thread.Threading;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.util.Set;

/**
 * The embedded Tomcat server, tuned so that mock clients keep what they relied on with Undertow, the server
 * that Echo used up to Spring Boot 3. Spring Boot 4 no longer supports Undertow.
 */
@Configuration(proxyBeanMethods = false)
public final class HttpServerConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(HttpServerConfiguration.class);

    public HttpServerConfiguration(@Value("${echo.http.server:tomcat}") String server) {
        if (!Set.of("undertow", "tomcat").contains(server)) {
            throw new IllegalArgumentException("echo.http.server must be tomcat");
        }
        // Settings written for an earlier version must not stop the server from starting.
        if (server.equals("undertow")) {
            LOG.warn("Undertow is no longer available; Echo runs on Tomcat. Remove ECHO_HTTP_SERVER=undertow.");
        }
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatCompatibilityCustomizer() {
        return factory -> {
            factory.setProtocol(UnderscoreHostHttp11Protocol.class.getName());
            factory.addContextValves(new TomcatConnection.CaptureValve());
            factory.addConnectorCustomizers(connector -> {
                // Let Spring Security's firewall judge encoded slashes.
                connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue());
                connector.setProperty("maxHeaderCount", "200");
                connector.setProperty("useKeepAliveResponseHeader", "false");
                // Tomcat's default of 8 KB takes 32 system calls for a 256 KB response and costs a third of the
                // throughput; larger buffers than this gain nothing. Each open connection holds one.
                connector.setProperty("socket.directBuffer", "true");
                connector.setProperty("socket.appWriteBufSize", "32768");
                // Tomcat takes DATA frames below 1 KB for an attack and cuts the connection, but curl sends many
                // of them in an upload of a few megabytes. Only floods of empty frames are still refused.
                for (var upgrade : connector.findUpgradeProtocols()) {
                    if (upgrade instanceof Http2Protocol http2) http2.setOverheadDataThreshold(2);
                }
            });
        };
    }

    /** With virtual threads enabled (Java 21), Spring Boot's own choice stays in place. */
    @Bean
    @ConditionalOnThreading(Threading.PLATFORM)
    TomcatRequestPool tomcatRequestPool(TomcatServerProperties serverProperties) {
        return new TomcatRequestPool(serverProperties.getThreads().getMax());
    }

    @Bean
    FilterRegistrationBean<SseEndFilter> tomcatSseEndFilter() {
        var registration = new FilterRegistrationBean<>(new SseEndFilter());
        registration.addUrlPatterns("/mock/*");
        registration.setDispatcherTypes(DispatcherType.ASYNC);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /**
     * Ends an SSE stream normally after an error or abort event. Tomcat alone would cut the
     * connection in the middle of the stream, which strict clients report as a transport failure.
     */
    static final class SseEndFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException ended) {
                String type = response.getContentType();
                if (!response.isCommitted() || type == null || !type.startsWith("text/event-stream")) throw ended;
            }
        }
    }
}
