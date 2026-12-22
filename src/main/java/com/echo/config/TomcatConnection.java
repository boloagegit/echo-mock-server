package com.echo.config;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;

import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;

/** What mock requests need from Tomcat beyond the Servlet API. */
public final class TomcatConnection {
    private static final String ATTRIBUTE = TomcatConnection.class.getName();

    private TomcatConnection() { }

    /** Drops the connection without a response; null when Tomcat is not serving the request. Safe from any thread. */
    public static Runnable closer(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof org.apache.coyote.Response response
                ? () -> response.action(ActionCode.CLOSE_NOW, null) : null;
    }

    /** Drops the connection of a request that Tomcat is serving. Safe from any thread. */
    static void close(Response response) { response.getCoyoteResponse().action(ActionCode.CLOSE_NOW, null); }

    /** Tomcat reports header names in lower case, but templates may name them as the client wrote them. */
    public static Map<String, String> newHeaderMap() {
        return new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    }

    /** The Servlet API has no access to the connection, so remember Tomcat's own response object. */
    static final class CaptureValve extends ValveBase {
        CaptureValve() { super(true); }

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            request.setAttribute(ATTRIBUTE, response.getCoyoteResponse());
            getNext().invoke(request, response);
        }
    }
}
