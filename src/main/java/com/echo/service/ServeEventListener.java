package com.echo.service;

/**
 * Receiving {@link ServeEvent}. Called synchronously on the thread handling the request, the implementation is non-blocking; the implementation requiring I/O queues itself.
 * <p>
 * The exception thrown by {@link #critical()} for listener (request record) of true will be uploaded: HTTP will return 503, and JMS will fail the delivery for resend;
 * Other listener exceptions will only be recorded and will not affect the response.
 */
public interface ServeEventListener {

    void onServed(ServeEvent event);

    /**
     * Unknown extensions keep the existing text path. Return false only when the listener ignores the
     * response body or uses {@link ServeEvent#responseBodyForCapture(int)} with a bounded limit.
     */
    default boolean requiresFullResponseBody() {
        return true;
    }

    default boolean critical() {
        return false;
    }

    /** Return true when this listener is disabled and does not need ServeEvent construction. */
    default boolean inactive() {
        return false;
    }
}
