package com.echo.perf;

import com.echo.config.JmsProperties;
import com.echo.jms.JmsTargetForwarder;
import com.echo.jms.target.ArtemisFactoryProvider;
import jakarta.jms.Connection;
import jakarta.jms.Message;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class JmsForwardPerformanceTest {

    private static final String BROKER_URL = "vm://9580";
    private static final String TARGET_QUEUE = "BENCH.TARGET";

    @TempDir
    Path data;

    private ActiveMQServer broker;
    private Connection responderConn;
    private JmsTargetForwarder forwarder;
    private final AtomicBoolean running = new AtomicBoolean(true);

    @AfterEach
    void tearDown() throws Exception {
        running.set(false);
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

    @Test
    void benchmarkJmsForwardThroughputAndConcurrency() throws Exception {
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

        // Start 4 downstream responder sessions on BENCH.TARGET
        ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(BROKER_URL);
        responderConn = cf.createConnection();
        responderConn.start();
        List<Session> responderSessions = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Session s = responderConn.createSession(false, Session.AUTO_ACKNOWLEDGE);
            Queue q = s.createQueue(TARGET_QUEUE);
            MessageConsumer consumer = s.createConsumer(q);
            MessageProducer producer = s.createProducer(null);
            consumer.setMessageListener(msg -> {
                try {
                    if (msg instanceof TextMessage tm && msg.getJMSReplyTo() != null) {
                        TextMessage reply = s.createTextMessage("ACK:" + tm.getText());
                        if (msg.getJMSCorrelationID() != null) {
                            reply.setJMSCorrelationID(msg.getJMSCorrelationID());
                        } else if (msg.getJMSMessageID() != null) {
                            reply.setJMSCorrelationID(msg.getJMSMessageID());
                        }
                        producer.send(msg.getJMSReplyTo(), reply);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("Responder failed", e);
                }
            });
            responderSessions.add(s);
        }

        JmsProperties props = new JmsProperties();
        props.setEnabled(true);
        props.getForward().setReuseReplyQueue(true);
        JmsProperties.Target target = props.getTarget();
        target.setEnabled(true);
        target.setType("artemis");
        target.setServerUrl(BROKER_URL);
        target.setQueue(TARGET_QUEUE);
        target.setTimeoutSeconds(5);

        forwarder = new JmsTargetForwarder(props, List.of(new ArtemisFactoryProvider()));

        // Warmup 50 forwards
        for (int i = 0; i < 50; i++) {
            String reply = forwarder.forward("warmup-" + i, null);
            assertThat(reply).isEqualTo("ACK:warmup-" + i);
        }

        // Measure 4 concurrent callers x 250 = 1,000 real Artemis forwards
        int threads = 4;
        int perThread = 250;
        int total = threads * perThread;
        long[] latenciesNs = new long[total];
        AtomicInteger failures = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        long wallStart = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    for (int i = 0; i < perThread; i++) {
                        String payload = "msg-" + tid + "-" + i;
                        long t0 = System.nanoTime();
                        String reply = forwarder.forward(payload, null);
                        long dt = System.nanoTime() - t0;
                        latenciesNs[tid * perThread + i] = dt;
                        if (!("ACK:" + payload).equals(reply)) {
                            failures.incrementAndGet();
                        }
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            }));
        }
        startGate.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        long wallNs = System.nanoTime() - wallStart;
        pool.shutdown();
        for (Session s : responderSessions) {
            s.close();
        }
        cf.close();

        assertThat(failures.get()).isZero();
        Arrays.sort(latenciesNs);
        double p50Ms = latenciesNs[(int) (total * 0.50)] / 1e6;
        double p99Ms = latenciesNs[(int) (total * 0.99)] / 1e6;
        double rps = total / (wallNs / 1e9);
        System.out.printf("[PERF_JMS] jms_forward_4x250: rps=%.1f, p50=%.2fms, p99=%.2fms, total_ms=%.1f, failures=%d%n",
                rps, p50Ms, p99Ms, wallNs / 1e6, failures.get());
    }
}
