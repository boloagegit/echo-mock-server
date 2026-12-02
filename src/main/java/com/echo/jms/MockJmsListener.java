package com.echo.jms;

import com.echo.config.JmsProperties;
import com.echo.core.match.RegexStackCapacityException;
import com.echo.diagnostics.TransactionDiagnostics;
import com.echo.diagnostics.TransactionDiagnostics.Trace;
import com.echo.diagnostics.JmsDiagnosticMetadata;
import com.echo.entity.Protocol;
import com.echo.pipeline.JmsMockPipeline;
import com.echo.pipeline.MockRequest;
import com.echo.pipeline.PipelineResult;
import com.echo.service.RequestLogUnavailableException;
import jakarta.jms.*;
import lombok.extern.slf4j.Slf4j;
import org.apache.activemq.artemis.jms.client.ActiveMQMessage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

import java.lang.IllegalStateException;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JMS message listener: mock the request or forward it to the target JMS server.
 */
@Component
@ConditionalOnProperty(name = "echo.jms.enabled", havingValue = "true")
@Slf4j
public class MockJmsListener {

    private final JmsConnectionManager connectionManager;
    private final JmsProperties jmsProperties;
    private final JmsMockPipeline jmsMockPipeline;
    private final JmsEndpointExtractor endpointExtractor;
    private final JmsMessageMemoryBudget memoryBudget;
    private final JmsRuntimeMetrics metrics;
    private TransactionDiagnostics diagnostics;

    @org.springframework.beans.factory.annotation.Autowired
    public void setDiagnostics(TransactionDiagnostics diagnostics) { this.diagnostics = diagnostics; }

    public MockJmsListener(JmsConnectionManager connectionManager,
                           JmsProperties jmsProperties,
                           JmsMockPipeline jmsMockPipeline,
                           JmsEndpointExtractor endpointExtractor,
                           JmsMessageMemoryBudget memoryBudget) {
        this(connectionManager, jmsProperties, jmsMockPipeline, endpointExtractor, memoryBudget, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MockJmsListener(JmsConnectionManager connectionManager,
                           JmsProperties jmsProperties, JmsMockPipeline jmsMockPipeline,
                           JmsEndpointExtractor endpointExtractor, JmsMessageMemoryBudget memoryBudget,
                           JmsRuntimeMetrics metrics) {
        this.connectionManager = connectionManager;
        this.jmsProperties = jmsProperties;
        this.jmsMockPipeline = jmsMockPipeline;
        this.endpointExtractor = endpointExtractor;
        this.memoryBudget = memoryBudget;
        this.metrics = metrics;
    }

    @JmsListener(destination = "${echo.jms.queue:ECHO.REQUEST}")
    public void onMessage(Message message) {
        Trace trace = diagnostics == null ? Trace.NONE : diagnostics.begin("JMS");
        JmsDiagnosticMetadata.inbound(trace, message, jmsProperties.getQueue());
        String outcome = "PROCESSING_ENDED";
        if (metrics != null) metrics.listenerStarted();
        try (ReservedPipelineResult processing = processMessage(message, trace)) {
            PipelineResult result = processing.result();
            if (trace.enabled()) {
                trace.event("PROCESSING_READY", "matched", result.isMatched(), "ruleId", result.getRuleId(),
                        "forwarded", result.getResponse() != null && result.getResponse().isForwarded(),
                        "fault", result.getFaultType(), "delayMs", result.getDelayMs());
            }

            // Apply JMS delays synchronously.
            if (result.getDelayMs() > 0) {
                Thread.sleep(result.getDelayMs());
            }

            // Check fault injection
            String faultType = result.getFaultType();
            if ("CONNECTION_RESET".equals(faultType)) {
                outcome = "FAULT_SKIP_REPLY";
                log.info("JMS fault injection: CONNECTION_RESET - skipping reply");
                return; // Don't send reply
            }
            if ("EMPTY_RESPONSE".equals(faultType)) {
                log.info("JMS fault injection: EMPTY_RESPONSE - sending empty reply");
                sendReply(message, "", trace);
                return;
            }

            // Reply to JMS message based on the result
            if (result.getResponse() != null) {
                sendReply(message, result.getResponse().getBody(), trace);
            } else {
                trace.event("REPLY_SKIPPED", "reason", "NO_RESPONSE");
            }

        } catch (JmsReplyDeliveryException e) {
            outcome = "REDELIVERY_REPLY_FAILED";
            // The opt-in policy delegates rollback to the source session owner; do not attempt another reply.
            throw e;
        } catch (InterruptedException e) {
            outcome = "INTERRUPTED";
            trace.failure("PROCESSING_FAILED", e);
            Thread.currentThread().interrupt();
            if (!trace.enabled()) log.warn("JMS processing interrupted before completion");
            throw new JmsProcessingInterruptedException(e);
        } catch (JmsMessageMemoryBudget.JmsMessageTooLargeException e) {
            outcome = "CAPACITY_REJECTED";
            trace.failure("PROCESSING_FAILED", e);
            // This is a deterministic poison input: it can never fit the hard
            // processing budget. Return an explicit error (when a reply address
            // exists) and acknowledge the failed request rather than creating
            // an endless redelivery hot-loop. Input admission precedes forwarding,
            // but reply admission occurs after the pipeline: downstream work may already have executed.
            if (!trace.enabled()) log.warn("JMS message or reply exceeds processing budget; processing may already have occurred: {}",
                    e.getMessage());
            sendErrorReply(message, "JMS message exceeds the configured processing capacity", trace);
        } catch (JmsMessageMemoryBudget.JmsMessageMemoryBudgetClosedException e) {
            outcome = "REDELIVERY_STOPPING";
            trace.failure("PROCESSING_FAILED", e);
            // A shutdown/interruption is transient; let the JMS container keep
            // its existing exception/redelivery semantics instead of acking.
            if (!trace.enabled()) log.warn("JMS message was not admitted because processing is stopping: {}",
                    e.getMessage());
            throw e;
        } catch (JmsMessageMemoryBudget.JmsMessageCapacityUnavailableException e) {
            outcome = "REDELIVERY_CAPACITY";
            trace.failure("PROCESSING_FAILED", e);
            // Transient pressure: do not acknowledge. Artemis keeps/redelivers
            // the request after another listener releases its reply headroom.
            if (!trace.enabled()) log.warn("JMS reply is waiting for memory capacity: {}", e.getMessage());
            throw e;
        } catch (RequestLogUnavailableException e) {
            outcome = "REDELIVERY_REQUEST_LOG_UNAVAILABLE";
            trace.failure("PROCESSING_FAILED", e);
            // The request log is part of the accepted-delivery contract. Keep
            // the JMS message on the broker until its durable hand-off recovers.
            if (!trace.enabled()) log.warn("JMS delivery retained because request logging is unavailable: {}",
                    e.getMessage());
            throw e;
        } catch (RegexStackCapacityException e) {
            outcome = "REDELIVERY_REGEX_CAPACITY";
            trace.failure("PROCESSING_FAILED", e);
            throw e;
        } catch (Exception e) {
            outcome = "PROCESSING_FAILED";
            trace.failure("PROCESSING_FAILED", e);
            if (!trace.enabled()) log.error("JMS processing error", e);
            sendErrorReply(message, e.getMessage(), trace);
        } finally {
            trace.end(outcome);
            if (metrics != null) metrics.listenerExited();
        }
    }

    private ReservedPipelineResult processMessage(Message message, Trace trace)
            throws JMSException, InterruptedException {
        JmsMessageMemoryBudget.Reservation requestReservation = null;
        JmsMessageMemoryBudget.Reservation replyReservation = null;
        try {
            long encodedBodyBytes = encodedTextBodyBytes(message);
            if (encodedBodyBytes > 0) {
                // getBodySize() is the complete message size; buffer size covers only the portion downloaded so far and must not be used.
                requestReservation = memoryBudget.reserveEncodedBody(encodedBodyBytes);
            }

            String body = extractBody(message);
            if (requestReservation == null) {
                requestReservation = memoryBudget.reserveText(body);
            }

            String queue = jmsProperties.getQueue();
            log.debug("JMS request received on queue: {}", queue);

            // Endpoint extraction scans only the target field; the pipeline evaluates rule conditions in one streaming pass without building a DOM.
            String endpointValue = endpointExtractor.extract(body, jmsProperties.getEndpointField());
            String endpointLabel = (endpointValue != null && !endpointValue.isBlank())
                    ? queue + " | " + endpointValue : queue;

            MockRequest mockRequest = MockRequest.builder()
                    .protocol(Protocol.JMS)
                    .path(endpointLabel)
                    .headers(messageHeaders(message, queue))
                    .body(body)
                    .clientIp("JMS")
                    .endpointValue(endpointValue)
                    .trace(trace)
                    .build();

            PipelineResult result = jmsMockPipeline.execute(mockRequest);
            String replyBody = shouldReserveReply(message, result)
                    ? result.getResponse().getBody()
                    : null;
            replyReservation = memoryBudget.tryReserveReplyText(replyBody);
            return new ReservedPipelineResult(result, requestReservation, replyReservation);
        } catch (RuntimeException | JMSException | InterruptedException | Error e) {
            if (replyReservation != null) {
                replyReservation.close();
            }
            if (requestReservation != null) {
                requestReservation.close();
            }
            throw e;
        }
    }

    /**
     * Copy message headers and properties into the shared request headers; templates can read them through <code>{{request.headers.JMSCorrelationID}}</code>.
     * Convert property values to strings; ignore unreadable headers or properties without disrupting message processing.
     */
    static Map<String, String> messageHeaders(Message message, String queue) {
        Map<String, String> headers = new LinkedHashMap<>();
        putIfPresent(headers, "JMSMessageID", () -> message.getJMSMessageID());
        putIfPresent(headers, "JMSCorrelationID", () -> message.getJMSCorrelationID());
        putIfPresent(headers, "JMSType", () -> message.getJMSType());
        putIfPresent(headers, "JMSDestination", () -> queue);
        Enumeration<?> names;
        try {
            names = message.getPropertyNames();
        } catch (JMSException | RuntimeException e) {
            log.debug("JMS property names could not be read: {}", e.getMessage());
            return headers;
        }
        while (names != null && names.hasMoreElements()) {
            String name = String.valueOf(names.nextElement());
            putIfPresent(headers, name, () -> message.getObjectProperty(name));
        }
        return headers;
    }

    private interface JmsValue {
        Object read() throws JMSException;
    }

    /** Some brokers throw for particular headers or properties; skip those unreadable entries without affecting message processing. */
    private static void putIfPresent(Map<String, String> headers, String name, JmsValue value) {
        try {
            Object read = value.read();
            if (read != null) {
                headers.put(name, String.valueOf(read));
            }
        } catch (JMSException | RuntimeException e) {
            log.debug("JMS header {} could not be read: {}", name, e.getMessage());
        }
    }

    private boolean shouldReserveReply(Message message, PipelineResult result) throws JMSException {
        if (message.getJMSReplyTo() == null || result.getResponse() == null) {
            return false;
        }
        String faultType = result.getFaultType();
        return !"CONNECTION_RESET".equals(faultType)
                && !"EMPTY_RESPONSE".equals(faultType);
    }

    private String extractBody(Message message) throws JMSException {
        if (message instanceof TextMessage textMessage) {
            return textMessage.getText();
        }
        return null;
    }

    private long encodedTextBodyBytes(Message message) {
        if (!(message instanceof TextMessage) || !(message instanceof ActiveMQMessage activeMQMessage)) {
            return -1;
        }
        var coreMessage = activeMQMessage.getCoreMessage();
        return coreMessage != null ? coreMessage.getBodySize() : -1;
    }

    private void sendReply(Message request, String responseBody, Trace trace) {
        try {
            Destination replyTo = request.getJMSReplyTo();
            if (replyTo == null) {
                trace.event("REPLY_SKIPPED", "reason", "NO_REPLY_TO");
                return;
            }

            var template = connectionManager.getJmsTemplate();
            if (template == null) {
                if (!jmsProperties.isRollbackOnReplyFailure()) {
                    trace.event("REPLY_SKIPPED", "reason", "NO_TEMPLATE");
                    return;
                }
                throw new IllegalStateException("JMS reply template is unavailable");
            }

            java.util.concurrent.atomic.AtomicReference<TextMessage> sent = trace.enabled()
                    ? new java.util.concurrent.atomic.AtomicReference<>() : null;
            if (trace.enabled()) trace.event("REPLY_SEND_BEGIN", "replyTo", JmsDiagnosticMetadata.destination(replyTo));
            template.send(replyTo, session -> {
                TextMessage reply = session.createTextMessage(responseBody);
                reply.setJMSCorrelationID(request.getJMSMessageID());
                if (sent != null) sent.set(reply);
                return reply;
            });
            if (sent != null && sent.get() != null) JmsDiagnosticMetadata.message(trace, "REPLY_SEND_RETURNED", sent.get());
            else trace.event("REPLY_SEND_RETURNED");
            if (metrics != null) metrics.replySent();
        } catch (Exception e) {
            trace.failure("REPLY_SEND_FAILED", e);
            if (metrics != null) metrics.replyFailed();
            if (!trace.enabled()) log.error("Failed to send reply: {}", e.getMessage());
            if (jmsProperties.isRollbackOnReplyFailure()) {
                throw new JmsReplyDeliveryException(e);
            }
        }
    }

    private void sendErrorReply(Message request, String error, Trace trace) {
        sendReply(request, "<error>" + error + "</error>", trace);
    }

    private static final class JmsReplyDeliveryException extends RuntimeException {
        private JmsReplyDeliveryException(Exception cause) {
            super("JMS reply delivery failed", cause);
        }
    }

    private static final class JmsProcessingInterruptedException extends RuntimeException {
        private JmsProcessingInterruptedException(InterruptedException cause) {
            super("JMS processing interrupted", cause);
        }
    }

    private record ReservedPipelineResult(
            PipelineResult result,
            JmsMessageMemoryBudget.Reservation requestReservation,
            JmsMessageMemoryBudget.Reservation replyReservation) implements AutoCloseable {
        @Override
        public void close() {
            replyReservation.close();
            requestReservation.close();
        }
    }
}
