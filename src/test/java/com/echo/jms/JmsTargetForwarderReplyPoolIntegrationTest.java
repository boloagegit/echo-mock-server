package com.echo.jms;

import com.echo.config.JmsProperties;
import com.echo.jms.target.ArtemisFactoryProvider;
import jakarta.jms.Connection;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.ActiveMQServers;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies safety invariants of opt-in {@code echo.jms.forward.reuse-reply-queue=true}
 * against a real embedded Artemis broker:
 * <ul>
 *   <li>A timed-out channel is discarded and its TemporaryQueue deleted so late replies
 *       never contaminate subsequent forwards.</li>
 *   <li>Cleanup cleanly closes all pooled channels and subsequent forwards recover.</li>
 * </ul>
 */
class JmsTargetForwarderReplyPoolIntegrationTest {

    private static final String BROKER_URL = "vm://9581";
    private static final String TARGET_QUEUE = "POOL.SAFETY.TARGET";

    @TempDir
    Path data;

    private ActiveMQServer broker;
    private Connection responderConn;
    private JmsTargetForwarder forwarder;

    @AfterEach
    void tearDown() throws Exception {
        if (forwarder != null) {
            forwarder.cleanup();
        }
        if (responderConn != null) {
            responderConn.close();
        }
        if (broker != null) {
            broker.stop();
        }
    }

    private void startBroker() throws Exception {
        ConfigurationImpl config = new ConfigurationImpl()
                .setPersistenceEnabled(false)
                .setSecurityEnabled(false)
                .setJournalDirectory(data.resolve("journal").toString())
                .setBindingsDirectory(data.resolve("bindings").toString())
                .setLargeMessagesDirectory(data.resolve("large").toString())
                .setPagingDirectory(data.resolve("paging").toString())
                .addAcceptorConfiguration("in-vm", BROKER_URL);
        broker = ActiveMQServers.newActiveMQServer(config);
        broker.start();
    }

    private JmsTargetForwarder createPooledForwarder(int timeoutSeconds) {
        JmsProperties props = new JmsProperties();
        props.setEnabled(true);
        props.getForward().setReuseReplyQueue(true);
        props.getForward().setSessionCacheSize(4);
        JmsProperties.Target target = props.getTarget();
        target.setEnabled(true);
        target.setType("artemis");
        target.setServerUrl(BROKER_URL);
        target.setQueue(TARGET_QUEUE);
        target.setTimeoutSeconds(timeoutSeconds);
        return new JmsTargetForwarder(props, List.of(new ArtemisFactoryProvider()));
    }

    @Test
    @DisplayName("Pooled reply channel discards TemporaryQueue on timeout so late replies never leak")
    void timeoutDiscardsPooledChannelAndPreventsLateReplyContamination() throws Exception {
        startBroker();

        CountDownLatch slowRequestArrived = new CountDownLatch(1);
        CountDownLatch releaseLateReply = new CountDownLatch(1);
        AtomicInteger lateReplyAttempted = new AtomicInteger();

        ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(BROKER_URL);
        responderConn = cf.createConnection();
        responderConn.start();
        Session responderSession = responderConn.createSession(false, Session.AUTO_ACKNOWLEDGE);
        Queue queue = responderSession.createQueue(TARGET_QUEUE);
        MessageConsumer consumer = responderSession.createConsumer(queue);
        MessageProducer producer = responderSession.createProducer(null);

        // Use a dedicated thread for the slow request so the listener stays responsive for request #3
        consumer.setMessageListener(msg -> {
            try {
                if (!(msg instanceof TextMessage tm) || msg.getJMSReplyTo() == null) return;
                String text = tm.getText();
                if ("SLOW".equals(text)) {
                    var replyTo = msg.getJMSReplyTo();
                    slowRequestArrived.countDown();
                    new Thread(() -> {
                        try {
                            releaseLateReply.await(5, TimeUnit.SECONDS);
                            try (Session lateSession = responderConn.createSession(false, Session.AUTO_ACKNOWLEDGE);
                                 MessageProducer lateProducer = lateSession.createProducer(null)) {
                                lateProducer.send(replyTo, lateSession.createTextMessage("STALE-LATE-REPLY"));
                            } catch (Exception expectedAfterDelete) {
                                // Expected: the timed-out TemporaryQueue was deleted
                            } finally {
                                lateReplyAttempted.incrementAndGet();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }, "late-reply-sender").start();
                } else {
                    producer.send(msg.getJMSReplyTo(), responderSession.createTextMessage("OK:" + text));
                }
            } catch (Exception e) {
                throw new IllegalStateException("Responder error", e);
            }
        });

        forwarder = createPooledForwarder(1);

        // 1. Prime pool with a normal request
        assertThat(forwarder.forward("FIRST", null)).isEqualTo("OK:FIRST");

        // 2. Trigger timeout on the pooled channel
        String timeoutResult = forwarder.forward("SLOW", null);
        assertThat(timeoutResult).contains("timeout");
        assertThat(slowRequestArrived.await(2, TimeUnit.SECONDS)).isTrue();

        // 3. Release the late reply targeting the old (discarded) TemporaryQueue
        releaseLateReply.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (lateReplyAttempted.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        // 4. Subsequent forwards MUST receive their own fresh replies, never STALE-LATE-REPLY
        for (int i = 0; i < 10; i++) {
            assertThat(forwarder.forward("AFTER-" + i, null)).isEqualTo("OK:AFTER-" + i);
        }

        // 5. Cleanup releases pooled channels, and a subsequent forward transparently reconnects
        forwarder.cleanup();
        assertThat(forwarder.forward("RECOVERED", null)).isEqualTo("OK:RECOVERED");

        responderSession.close();
        cf.close();
    }
}
