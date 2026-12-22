package com.echo.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.autoconfigure.web.servlet.UndertowServletWebServerFactoryCustomizer;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.embedded.undertow.UndertowBuilderCustomizer;
import org.springframework.boot.web.embedded.undertow.UndertowDeploymentInfoCustomizer;
import org.springframework.boot.web.embedded.undertow.UndertowServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.util.Set;

/**
 * Chooses the embedded HTTP server with {@code echo.http.server}. Undertow is the default; Tomcat is the
 * opt-in alternative that newer Spring Boot versions still support. Both are on the classpath, and Spring
 * Boot alone would then prefer Tomcat, so the Undertow factory is declared here.
 */
@Configuration(proxyBeanMethods = false)
public final class HttpServerConfiguration {

    public HttpServerConfiguration(@Value("${echo.http.server:undertow}") String server) {
        if (!Set.of("undertow", "tomcat").contains(server)) {
            throw new IllegalArgumentException("echo.http.server must be undertow or tomcat");
        }
    }

    /** Same beans as Spring Boot's own Undertow configuration. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "echo.http.server", havingValue = "undertow", matchIfMissing = true)
    static class UndertowServer {
        @Bean
        UndertowServletWebServerFactory undertowServletWebServerFactory(
                ObjectProvider<UndertowDeploymentInfoCustomizer> deploymentInfoCustomizers,
                ObjectProvider<UndertowBuilderCustomizer> builderCustomizers) {
            var factory = new UndertowServletWebServerFactory();
            factory.getDeploymentInfoCustomizers().addAll(deploymentInfoCustomizers.orderedStream().toList());
            factory.getBuilderCustomizers().addAll(builderCustomizers.orderedStream().toList());
            return factory;
        }

        @Bean
        UndertowServletWebServerFactoryCustomizer undertowServletWebServerFactoryCustomizer(
                ServerProperties serverProperties) {
            return new UndertowServletWebServerFactoryCustomizer(serverProperties);
        }
    }

    /** Spring Boot supplies the Tomcat factory; this only aligns behavior that mock clients can observe. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "echo.http.server", havingValue = "tomcat")
    static class TomcatServer {
        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatCompatibilityCustomizer() {
            return factory -> {
                factory.addContextValves(new TomcatConnection.CaptureValve());
                factory.addConnectorCustomizers(connector -> {
                    // Let Spring Security's firewall judge encoded slashes, as it does on Undertow.
                    connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue());
                    connector.setProperty("maxHeaderCount", "200");
                    connector.setProperty("useKeepAliveResponseHeader", "false");
                });
            };
        }

        @Bean
        FilterRegistrationBean<SseEndFilter> tomcatSseEndFilter() {
            var registration = new FilterRegistrationBean<>(new SseEndFilter());
            registration.addUrlPatterns("/mock/*");
            registration.setDispatcherTypes(DispatcherType.ASYNC);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }
    }

    /**
     * Ends an SSE stream normally after an error or abort event, as Undertow does. Tomcat would cut the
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
