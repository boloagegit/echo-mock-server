package com.echo.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Request size limits on Tomcat, which has no limit for the whole body. Undertow enforces the same limits
 * itself, see {@link ImportSizeLimitConfiguration}.
 */
final class RequestBodyLimitFilter extends OncePerRequestFilter {
    private final long serverLimit;
    private final ImportSizeLimitConfiguration.Limits imports;

    /** @param serverLimit bytes accepted by everything except rule imports; negative means unlimited */
    RequestBodyLimitFilter(long serverLimit, ImportSizeLimitConfiguration.Limits imports) {
        this.serverLimit = serverLimit;
        this.imports = imports;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean post = "POST".equals(request.getMethod());
        String path = request.getRequestURI();
        boolean json = post && ImportSizeLimitConfiguration.JSON_IMPORT_PATHS.contains(path);
        boolean upload = post && ImportSizeLimitConfiguration.UPLOAD_PATHS.contains(path);
        long limit = serverLimit;
        if (json || upload) {
            long wanted = json ? imports.json() : imports.upload();
            // A generous server-wide limit is never lowered for imports without a declared length.
            limit = wanted < 0 || serverLimit < 0 ? -1 : Math.max(wanted, serverLimit);
            long length = request.getContentLengthLong();
            if (wanted >= 0 && length > wanted) {
                refuseImport(request, response, length, wanted, json ? imports.json() : imports.file());
                return;
            }
        }
        if (upload && uploadedFileTooLarge(request)) {
            refuse(response, imports.file());
            return;
        }
        if (limit < 0) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getContentLengthLong() > limit) {
            refuse(response);
            return;
        }
        if (request.getContentLengthLong() >= 0 || request.getHeader("Transfer-Encoding") == null) {
            chain.doFilter(request, response);
            return;
        }
        var limited = new LimitedRequest(request, limit);
        chain.doFilter(limited, new HttpServletResponseWrapper(response) {
            // Spring MVC reports the failed read as 400, which the error page would turn into a 401.
            @Override
            public void sendError(int status) throws IOException {
                if (!limited.exceeded()) {
                    super.sendError(status);
                } else if (json) {
                    refuse(response, imports.json());
                } else {
                    refuse(response);
                }
            }

            @Override
            public void sendError(int status, String message) throws IOException {
                if (limited.exceeded()) sendError(status);
                else super.sendError(status, message);
            }
        });
    }

    /** Reads a moderately oversized upload to its end first, so that the client sees the explanation. */
    private static void refuseImport(HttpServletRequest request, HttpServletResponse response,
                                     long length, long limit, long shown) throws IOException {
        long drainable = ImportSizeLimitConfiguration.drainable(limit);
        if (length > drainable || request.getHeader("Expect") != null) {
            response.setHeader("Connection", "close");
        } else {
            request.getInputStream().transferTo(OutputStream.nullOutputStream());
        }
        refuse(response, shown);
    }

    private static void refuse(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setHeader("Connection", "close");
    }

    private static void refuse(HttpServletResponse response, long shown) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(ImportSizeLimitConfiguration.body(shown));
    }

    /**
     * Parses the upload now. Tomcat reports an oversized file only to Spring MVC, which would answer with an
     * empty 413; on Undertow a security filter already triggers the parsing. The result is kept by Tomcat.
     */
    private static boolean uploadedFileTooLarge(HttpServletRequest request) {
        try {
            request.getParts();
            return false;
        } catch (IOException | ServletException | IllegalStateException invalid) {
            // Anything but the size is reported by the import endpoint itself.
            return ImportSizeLimitConfiguration.isSizeLimitFailure(invalid);
        }
    }

    /** Raised while reading a body without Content-Length that passes the limit. */
    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException(long limit) { super("Request body exceeds " + limit + " bytes"); }
    }

    private static final class LimitedRequest extends HttpServletRequestWrapper {
        private final long limit;
        private LimitedStream stream;
        private BufferedReader reader;

        LimitedRequest(HttpServletRequest request, long limit) {
            super(request);
            this.limit = limit;
        }

        boolean exceeded() { return stream != null && stream.read > limit; }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) stream = new LimitedStream(super.getInputStream(), limit);
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                String charset = getCharacterEncoding();
                reader = new BufferedReader(new InputStreamReader(getInputStream(),
                        charset == null ? StandardCharsets.ISO_8859_1.name() : charset));
            }
            return reader;
        }
    }

    private static final class LimitedStream extends ServletInputStream {
        private final ServletInputStream source;
        private final long limit;
        private long read;

        LimitedStream(ServletInputStream source, long limit) {
            this.source = source;
            this.limit = limit;
        }

        private int counted(int count) throws IOException {
            if (count > 0) read += count;
            if (read > limit) throw new BodyTooLargeException(limit);
            return count;
        }

        @Override
        public int read() throws IOException {
            int value = source.read();
            counted(value < 0 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            return counted(source.read(target, offset, length));
        }

        @Override
        public int available() throws IOException { return source.available(); }

        @Override
        public void close() throws IOException { source.close(); }

        @Override
        public boolean isFinished() { return source.isFinished(); }

        @Override
        public boolean isReady() { return source.isReady(); }

        @Override
        public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
    }
}
