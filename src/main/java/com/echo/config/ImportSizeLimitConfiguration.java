package com.echo.config;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.protocol.http.HttpContinue;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.boot.web.embedded.undertow.UndertowServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * Size limits for rule imports, kept apart from the server-wide request limit.
 *
 * <ul>
 *   <li>JSON imports ({@link #JSON_IMPORT_PATHS}) accept up to {@code echo.import.max-json-size}. The
 *   server-wide {@code server.undertow.max-http-post-size} (10MB) also guards mock traffic and stays as
 *   it is, but a 2000-rule export with a few KB of response per rule is larger than that.</li>
 *   <li>Excel/OpenAPI uploads accept files up to {@code spring.servlet.multipart.max-file-size}.</li>
 * </ul>
 *
 * <p>An Undertow handler raises the limit for these ADMIN-only paths before anything reads the body
 * (Spring Security still authorizes them) and refuses a larger declared Content-Length at once. A
 * filter in front of Spring Security explains limits hit while reading. Either way the answer is 413
 * with a JSON body naming the limit; before, it was an empty 413, or a 401 when a security filter
 * happened to parse the upload.</p>
 */
@Configuration(proxyBeanMethods = false)
public class ImportSizeLimitConfiguration {

    public static final String CODE = "IMPORT_TOO_LARGE";
    /** Room for multipart boundaries, part headers and small form fields around the file. */
    static final long MULTIPART_OVERHEAD_BYTES = 64 * 1024;
    /** Oversized bodies up to this many times the limit are read and discarded before the 413. */
    static final long DRAIN_LIMIT_FACTOR = 4;
    static final long MIN_DRAIN_BYTES = 128L * 1024 * 1024;

    static final Set<String> JSON_IMPORT_PATHS = Set.of(
            "/api/admin/rules/import/preview",
            "/api/admin/rules/import/confirm",
            "/api/admin/rules/import-batch",
            "/api/admin/rules/import",
            "/api/admin/rules/import-openapi/confirm",
            "/api/admin/responses/import-batch");
    static final Set<String> UPLOAD_PATHS = Set.of(
            "/api/admin/rules/import-excel/parse",
            "/api/admin/rules/import-excel",
            "/api/admin/rules/import-openapi/preview");

    /** Limits in bytes; a negative value means unlimited. */
    record Limits(long json, long file) {
        /** Largest multipart Content-Length accepted for one file. */
        long upload() {
            return file < 0 ? -1 : file + MULTIPART_OVERHEAD_BYTES;
        }
    }

    @Bean
    Limits importSizeLimits(@Value("${echo.import.max-json-size:32MB}") DataSize maxJsonSize,
                            MultipartProperties multipart) {
        if (maxJsonSize.toBytes() <= 0) {
            throw new IllegalArgumentException("echo.import.max-json-size must be positive");
        }
        return new Limits(maxJsonSize.toBytes(), fileLimitBytes(multipart));
    }

    @Bean
    WebServerFactoryCustomizer<UndertowServletWebServerFactory> importSizeLimitCustomizer(Limits limits) {
        return factory -> factory.addDeploymentInfoCustomizers(info ->
                info.addInitialHandlerChainWrapper(next -> new RaiseEntityLimit(next, limits)));
    }

    /** Tomcat counterpart of the handler above. It also applies the server-wide limit, which Tomcat lacks. */
    @Bean
    @ConditionalOnProperty(name = "echo.http.server", havingValue = "tomcat")
    FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(Limits limits,
            @Value("${server.undertow.max-http-post-size:-1B}") DataSize serverLimit) {
        var registration = new FilterRegistrationBean<>(new RequestBodyLimitFilter(serverLimit.toBytes(), limits));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 3);
        return registration;
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> importSizeLimitFilter(Limits limits) {
        var registration = new FilterRegistrationBean<OncePerRequestFilter>(new ExplainFilter(limits));
        registration.setName("importSizeLimit");
        // Before Spring Security, whose filters may parse a multipart body.
        registration.setOrder(SecurityProperties.DEFAULT_FILTER_ORDER - 1);
        registration.addUrlPatterns("/api/admin/*");
        return registration;
    }

    /** The upload limit shown to users: one file, or the whole request when only that is limited. */
    public static long fileLimitBytes(MultipartProperties properties) {
        long file = bytes(properties.getMaxFileSize());
        long request = bytes(properties.getMaxRequestSize());
        if (file < 0) return request;
        if (request < 0) return file;
        return Math.min(file, request);
    }

    private static long bytes(DataSize size) {
        return size == null ? -1 : size.toBytes();
    }

    /** Largest refused body that is still read and discarded, see {@link #DRAIN_LIMIT_FACTOR}. */
    static long drainable(long limit) {
        return Math.max(MIN_DRAIN_BYTES, limit > Long.MAX_VALUE / DRAIN_LIMIT_FACTOR
                ? Long.MAX_VALUE : limit * DRAIN_LIMIT_FACTOR);
    }

    /** JSON body for a 413: {@code code}, {@code error} and {@code maxBytes}. */
    public static String body(long maxBytes) {
        return "{\"code\":\"" + CODE + "\",\"error\":\"The import is larger than the "
                + maxBytes + "-byte limit\",\"maxBytes\":" + maxBytes + "}";
    }

    private static boolean isMultipart(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    /**
     * Raises Undertow's entity limit for the import paths only, before the body is read, and answers
     * a declared Content-Length above the import limit right away: a response written later by the
     * servlet is discarded when Undertow then fails to drain the oversized body.
     */
    static final class RaiseEntityLimit implements HttpHandler {
        private final HttpHandler next;
        private final Limits limits;

        RaiseEntityLimit(HttpHandler next, Limits limits) {
            this.next = next;
            this.limits = limits;
        }

        @Override
        public void handleRequest(HttpServerExchange exchange) throws Exception {
            if (Methods.POST.equals(exchange.getRequestMethod()) && exchange.isRequestChannelAvailable()) {
                String path = exchange.getRelativePath();
                boolean json = JSON_IMPORT_PATHS.contains(path);
                if (json || UPLOAD_PATHS.contains(path)) {
                    long wanted = json ? limits.json() : limits.upload();
                    long length = exchange.getRequestContentLength();
                    if (wanted >= 0 && length > wanted) {
                        rejectDeclaredLength(exchange, length, wanted, body(json ? limits.json() : limits.file()));
                        return;
                    }
                    long current = exchange.getMaxEntitySize();
                    if (current > 0 && (wanted < 0 || wanted > current)) {
                        exchange.setMaxEntitySize(wanted < 0 ? 0 : wanted);
                    }
                }
            }
            next.handleRequest(exchange);
        }

        /**
         * Answers 413 for a declared Content-Length above the limit. Closing the connection while the
         * client is still sending makes some TCP stacks (notably Windows) reset it, and the client then
         * never sees the answer; so a body up to {@link #DRAIN_LIMIT_FACTOR} times the limit (at least
         * {@link #MIN_DRAIN_BYTES}) is read and discarded first. Larger bodies, and clients waiting for
         * 100-continue, are answered at once and the connection is closed.
         */
        private static void rejectDeclaredLength(HttpServerExchange exchange, long length, long limit, String body) {
            if (length > drainable(limit) || HttpContinue.requiresContinueResponse(exchange)) {
                exchange.setPersistent(false);
                sendTooLarge(exchange, body);
                return;
            }
            exchange.setMaxEntitySize(length);
            exchange.getRequestReceiver().receivePartialBytes(
                    (ex, ignored, last) -> { if (last) sendTooLarge(ex, body); },
                    (ex, error) -> { ex.setPersistent(false); ex.endExchange(); });
        }

        private static void sendTooLarge(HttpServerExchange exchange, String body) {
            exchange.setStatusCode(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            exchange.getResponseSender().send(body);
        }
    }

    /**
     * Explains a size failure found while the body is read (no Content-Length, or a multipart file
     * above its own limit), instead of an empty 413 or the 401 a security filter would turn it into.
     */
    static final class ExplainFilter extends OncePerRequestFilter {
        private final Limits limits;

        ExplainFilter(Limits limits) {
            this.limits = limits;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            return !"POST".equals(request.getMethod())
                    || (!isMultipart(request.getContentType()) && !isJsonImport(request));
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            long shown = isMultipart(request.getContentType()) ? limits.file() : limits.json();
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException e) {
                // Bodies without Content-Length are only measured while being read, possibly by a
                // security filter reading parameters; explain that failure instead of a 401 or 500.
                if (!isSizeLimitFailure(e) || response.isCommitted()) throw e;
                response.reset();
                reject(response, shown);
            }
        }

        private static boolean isJsonImport(HttpServletRequest request) {
            return JSON_IMPORT_PATHS.contains(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
        }

        private static void reject(HttpServletResponse response, long maxBytes) throws IOException {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(body(maxBytes));
        }
    }

    /** Spring's own exception, or the servlet container's (Undertow/Tomcat) size-limit exceptions. */
    static boolean isSizeLimitFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof MaxUploadSizeExceededException
                    || current instanceof RequestBodyLimitFilter.BodyTooLargeException) return true;
            String name = current.getClass().getSimpleName();
            if (name.equals("FileTooLargeException") || name.equals("RequestTooBigException")
                    || name.equals("FileSizeLimitExceededException") || name.equals("SizeLimitExceededException")) {
                return true;
            }
            if (current.getCause() == current) break;
        }
        return false;
    }
}
