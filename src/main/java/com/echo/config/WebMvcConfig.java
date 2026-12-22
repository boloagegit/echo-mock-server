package com.echo.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.client5.http.ssl.TrustAllStrategy;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * Web MVC Configuration.
 * Configures static resource handling and view controllers.
 */
@Configuration
@Import(HttpTlsPolicy.class)
public class WebMvcConfig implements WebMvcConfigurer {
    private final HttpTlsPolicy tlsPolicy;

    public WebMvcConfig() {
        this(HttpTlsPolicy.compatible());
    }

    @Autowired
    public WebMvcConfig(HttpTlsPolicy tlsPolicy) {
        this.tlsPolicy = tlsPolicy;
    }
    private static final List<MediaType> PROBE_DEFAULT_MEDIA_TYPES = List.of(MediaType.APPLICATION_JSON);
    /** JSON first; the wildcard keeps endpoints that only produce another type, such as the Excel template, reachable. */
    private static final List<MediaType> API_DEFAULT_MEDIA_TYPES = List.of(MediaType.APPLICATION_JSON, MediaType.ALL);
    private static final List<MediaType> BINARY_DEFAULT_MEDIA_TYPES = List.of(MediaType.APPLICATION_OCTET_STREAM);

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
        registry.setOrder(Ordered.HIGHEST_PRECEDENCE);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/index.html")
                .addResourceLocations("classpath:/static/")
                .setCachePeriod(0);
        
        // WebJar URLs carry no version, so browsers may keep them but must revalidate (304 when unchanged).
        registry.addResourceHandler("/webjars/**")
                .addResourceLocations("classpath:/META-INF/resources/webjars/")
                .setCacheControl(CacheControl.noCache())
                .resourceChain(true);
    }

    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
        configurer
            .favorParameter(false)
            .ignoreAcceptHeader(false)
            .defaultContentTypeStrategy(request -> {
                HttpServletRequest servlet = request.getNativeRequest(HttpServletRequest.class);
                String path = null;
                if (servlet != null) {
                    // Path info handles a prefixed DispatcherServlet; servlet path excludes
                    // the context path for the normal '/' mapping. Do not read/parse a body.
                    path = servlet.getPathInfo() != null ? servlet.getPathInfo() : servlet.getServletPath();
                }
                boolean probe = "/actuator/health/liveness".equals(path)
                        || "/actuator/health/readiness".equals(path);
                // A plain curl/kube probe sends */* (or no Accept). The console API answers those with
                // JSON as well; the binary fallback used to turn them into 406, or 401 when anonymous.
                // Keep every other path's original fallback and honor explicit Accept headers.
                if (probe) {
                    return PROBE_DEFAULT_MEDIA_TYPES;
                }
                return path != null && path.startsWith("/api/") ? API_DEFAULT_MEDIA_TYPES : BINARY_DEFAULT_MEDIA_TYPES;
            })
            .mediaType("css", MediaType.valueOf("text/css"))
            .mediaType("js", MediaType.valueOf("application/javascript"))
            .mediaType("html", MediaType.TEXT_HTML);
    }

    @Bean
    public RestTemplate restTemplate() throws Exception {
        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(30)
                .setMaxConnPerRoute(10)
                .setSSLSocketFactory(SSLConnectionSocketFactoryBuilder.create()
                        .setSslContext(tlsPolicy.legacyVerificationEnabled()
                                ? tlsPolicy.verifiedContext()
                                : SSLContextBuilder.create().loadTrustMaterial(null, TrustAllStrategy.INSTANCE).build())
                        .setHostnameVerifier(tlsPolicy.legacyVerificationEnabled()
                                ? new DefaultHostnameVerifier() : NoopHostnameVerifier.INSTANCE)
                        .build())
                .build();
        CloseableHttpClient httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                        .setConnectTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(5))
                        .setConnectionRequestTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(30))
                        .build())
                .build();
        HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(httpClient);
        RestTemplate restTemplate = new RestTemplate(factory);
        // Do not treat 4xx/5xx as exceptions, let proxy correctly return the original status code
        restTemplate.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                return false;
            }
        });
        return restTemplate;
    }
}
