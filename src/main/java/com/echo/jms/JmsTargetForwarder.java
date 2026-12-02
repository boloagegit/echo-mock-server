package com.echo.jms;

import com.echo.config.JmsProperties;
import com.echo.diagnostics.JmsDiagnosticMetadata;
import com.echo.diagnostics.TransactionDiagnostics.Trace;
import com.echo.jms.target.JmsTargetFactoryProvider;
import com.echo.service.JmsTargetConnectionService;

import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TemporaryQueue;
import jakarta.jms.TextMessage;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * JMS forwarder - forwards message to destination JMS Server.
 * Support multiple JMS providers using the {@link JmsTargetFactoryProvider} strategy interface.
 */
@Component
@ConditionalOnProperty(name = "echo.jms.enabled", havingValue = "true")
@Slf4j
public final class JmsTargetForwarder {

    private final Supplier<Optional<JmsTargetConnectionService.ResolvedTarget>> targetResolver;
    private final JmsTargetConnectionService connectionService;
    private final List<JmsTargetFactoryProvider> factoryProviders;
    private final JmsRuntimeMetrics metrics;
    private final Map<String, TargetClient> selectedTargetClients = new ConcurrentHashMap<>();
    private volatile ConnectionFactory targetFactory;
    private volatile Connection targetConnection;
    private volatile ReplyChannelPool legacyReplyPool;
    private volatile String activeTargetKey;
    private volatile int sessionCacheSize;
    private volatile boolean boundedWaitsEnabled;
    private volatile boolean reuseReplyQueue;

    /** Configured once by Spring, or explicitly by standalone clients before their first use. */
    @Autowired
    public void configureResources(JmsProperties properties) {
        sessionCacheSize = properties.getForward().getSessionCacheSize();
        boundedWaitsEnabled = properties.getForward().isBoundedWaitsEnabled();
        reuseReplyQueue = properties.getForward().isReuseReplyQueue();
    }

    @Autowired
    public JmsTargetForwarder(JmsTargetConnectionService connectionService,
                              List<JmsTargetFactoryProvider> factoryProviders, JmsRuntimeMetrics metrics) {
        this(connectionService::resolveActive, connectionService, factoryProviders, metrics);
    }

    public JmsTargetForwarder(JmsTargetConnectionService connectionService,
                              List<JmsTargetFactoryProvider> factoryProviders) {
        this(connectionService, factoryProviders, null);
    }

    /** Backward-compatible constructor used by existing standalone tests and integrations. */
    public JmsTargetForwarder(JmsProperties jmsProperties,
                              List<JmsTargetFactoryProvider> factoryProviders) {
        this(jmsProperties, factoryProviders, null);
    }

    public JmsTargetForwarder(JmsProperties jmsProperties,
                              List<JmsTargetFactoryProvider> factoryProviders, JmsRuntimeMetrics metrics) {
        this(() -> legacyTarget(jmsProperties), null, factoryProviders, metrics);
        configureResources(jmsProperties);
    }

    private JmsTargetForwarder(
            Supplier<Optional<JmsTargetConnectionService.ResolvedTarget>> targetResolver,
            JmsTargetConnectionService connectionService,
            List<JmsTargetFactoryProvider> factoryProviders, JmsRuntimeMetrics metrics) {
        this.targetResolver = targetResolver;
        this.connectionService = connectionService;
        this.factoryProviders = factoryProviders;
        this.metrics = metrics;
    }

    @jakarta.annotation.PreDestroy
    public synchronized void cleanup() {
        closeLegacyReplyPool();
        if (targetConnection != null) {
            try {
                targetConnection.close();
            } catch (Exception e) {
                log.debug("Error closing target JMS connection: {}", e.getMessage());
            }
        }
        targetConnection = null;
        closeFactory();
        activeTargetKey = null;
        List<TargetClient> selected;
        synchronized (selectedTargetClients) {
            selected = detachSelectedClients("", null);
        }
        selected.forEach(TargetClient::close);
    }

    private void closeLegacyReplyPool() {
        ReplyChannelPool pool = legacyReplyPool;
        legacyReplyPool = null;
        if (pool != null) {
            pool.closeAll();
        }
    }

    /**
     * Forward message to target JMS Server, waiting for response
     * Use target.queue as the destination queue, rather than the source queue.
     */
    public String forward(String body, Message originalMessage) {
        return forwardWithMetadata(body, originalMessage).body();
    }

    /** Forward and return the actual target without credentials, for request logging. */
    public ForwardResult forwardWithMetadata(String body, Message originalMessage) {
        return forwardWithMetadata(body, originalMessage, Trace.NONE);
    }

    public ForwardResult forwardWithMetadata(String body, Message originalMessage, Trace trace) {
        if (metrics != null) metrics.forwardStarted();
        try {
            return forwardDefaultWithMetadata(body, originalMessage, trace);
        } catch (RuntimeException e) {
            if (metrics != null) metrics.forwardFailed();
            throw e;
        } finally {
            if (metrics != null) metrics.forwardExited();
        }
    }

    /** Select once for an unmatched request; execution keeps the same connection and reply semantics. */
    public Optional<Supplier<ForwardResult>> prepareDefaultForward(String body, Message originalMessage, Trace trace) {
        return targetResolver.get().map(resolved -> () -> {
            if (metrics != null) metrics.forwardStarted();
            try {
                return new ForwardResult(forwardResolved(body, originalMessage, resolved, trace),
                        describeTarget(resolved));
            } catch (RuntimeException e) {
                if (metrics != null) metrics.forwardFailed();
                throw e;
            } finally {
                if (metrics != null) metrics.forwardExited();
            }
        });
    }

    private ForwardResult forwardDefaultWithMetadata(String body, Message originalMessage, Trace trace) {
        Optional<JmsTargetConnectionService.ResolvedTarget> selected = targetResolver.get();
        if (selected.isEmpty()) {
            trace.event("FORWARD_UNAVAILABLE", "reason", "NO_DEFAULT_TARGET");
            return new ForwardResult(
                    "<error>No default JMS target connection configured</error>", null);
        }
        JmsTargetConnectionService.ResolvedTarget resolved = selected.get();
        return new ForwardResult(forwardResolved(body, originalMessage, resolved, trace),
                describeTarget(resolved));
    }

    private String forwardResolved(String body, Message originalMessage,
                                   JmsTargetConnectionService.ResolvedTarget resolved, Trace trace) {
        JmsProperties.Target target = resolved.target();
        selected(trace, resolved, target);
        trace.stage("CONNECT");

        try {
            if (connectionService != null) {
                return exchangeSelected(body, originalMessage, resolved, trace);
            }
            ConnectionFactory factory = getOrCreateFactory(resolved);
            Connection conn = getConnection(factory, resolved.cacheKey());
            return exchange(body, originalMessage, target, conn,
                    legacyReplyPool, () -> resetConnection(resolved.cacheKey()), trace);

        } catch (JMSException e) {
            trace.failure("FORWARD_FAILED", e);
            if (metrics != null) metrics.forwardFailed();
            if (connectionService == null) {
                resetConnection(resolved.cacheKey());
            }
            if (!trace.enabled()) log.error("Failed to forward to target JMS (connection reset): {}", e.getMessage());
            return "<error>JMS forward error: " + e.getMessage() + "</error>";
        } catch (Exception e) {
            trace.failure("FORWARD_FAILED", e);
            if (metrics != null) metrics.forwardFailed();
            if (!trace.enabled()) log.error("Failed to forward to target JMS: {}", e.getMessage());
            return "<error>JMS forward error: " + e.getMessage() + "</error>";
        }
    }

    /**
     * Forwards through the connection selected by a matched JMS rule.
     * Default forwarding keeps the existing hot connection path. Explicit profiles use isolated
     * clients so concurrent rules targeting different brokers never close each other's connection.
     */
    public String forward(String body, Message originalMessage, String connectionId,
                          boolean useDefaultConnection) {
        return forwardWithMetadata(body, originalMessage, connectionId, useDefaultConnection).body();
    }

    /** Forward the connection selected according to the rules and return secure target information. */
    public ForwardResult forwardWithMetadata(String body, Message originalMessage,
                                             String connectionId,
                                             boolean useDefaultConnection) {
        return forwardWithMetadata(body, originalMessage, connectionId, useDefaultConnection, Trace.NONE);
    }

    public ForwardResult forwardWithMetadata(String body, Message originalMessage,
                                             String connectionId, boolean useDefaultConnection, Trace trace) {
        if (useDefaultConnection) {
            return forwardWithMetadata(body, originalMessage, trace);
        }
        if (connectionService == null) {
            trace.event("FORWARD_UNAVAILABLE", "reason", "NAMED_TARGET_UNAVAILABLE");
            return new ForwardResult(
                    "<error>Named JMS target connections are unavailable</error>", null);
        }
        JmsTargetConnectionService.ResolvedTarget resolved = null;
        if (metrics != null) metrics.forwardStarted();
        try {
            trace.stage("SELECT_TARGET");
            resolved = connectionService.resolveEnabled(connectionId);
            selected(trace, resolved, resolved.target());
            return new ForwardResult(exchangeSelected(body, originalMessage, resolved, trace),
                    describeTarget(resolved));
        } catch (JMSException e) {
            trace.failure("FORWARD_FAILED", e);
            if (metrics != null) metrics.forwardFailed();
            if (!trace.enabled()) log.error("Failed to forward to selected JMS target (connection reset): {}",
                    e.getMessage());
            return new ForwardResult(
                    "<error>JMS forward error: " + e.getMessage() + "</error>",
                    describeTarget(resolved));
        } catch (Exception e) {
            trace.failure("FORWARD_FAILED", e);
            if (metrics != null) metrics.forwardFailed();
            if (!trace.enabled()) log.error("Failed to forward to selected JMS target: {}", e.getMessage());
            return new ForwardResult(
                    "<error>JMS forward error: " + e.getMessage() + "</error>",
                    resolved == null ? null : describeTarget(resolved));
        } finally {
            if (metrics != null) metrics.forwardExited();
        }
    }

    private static void selected(Trace trace, JmsTargetConnectionService.ResolvedTarget resolved,
                                 JmsProperties.Target target) {
        trace.event("FORWARD_BEGIN", "connectionRevision", resolved.cacheKey(),
                "source", resolved.legacy() ? "CONFIG" : "DATABASE", "provider", target.getType(),
                "queue", target.getQueue(), "timeoutMs", target.getTimeoutSeconds() * 1000L);
    }

    private static String describeTarget(JmsTargetConnectionService.ResolvedTarget resolved) {
        JmsProperties.Target target = resolved.target();
        return resolved.name() + " | " + sanitizeServerUrl(target.getServerUrl())
                + " | " + target.getQueue();
    }

    static String sanitizeServerUrl(String serverUrl) {
        if (serverUrl == null || serverUrl.isBlank()) {
            return "-";
        }
        String sanitized = serverUrl.trim();
        int queryStart = sanitized.indexOf('?');
        if (queryStart >= 0) {
            sanitized = sanitized.substring(0, queryStart);
        }
        int fragmentStart = sanitized.indexOf('#');
        if (fragmentStart >= 0) {
            sanitized = sanitized.substring(0, fragmentStart);
        }
        return sanitized.replaceAll("(?i)([a-z][a-z0-9+.-]*://)[^/@\\s]+@", "$1");
    }

    public record ForwardResult(String body, String target) {
    }

    private void resetConnection(String expectedTargetKey) {
        synchronized (this) {
            // A request using the retired profile must never reset the newly selected connection.
            if (activeTargetKey != null && !activeTargetKey.equals(expectedTargetKey)) {
                return;
            }
            if (targetConnection != null) {
                closeLegacyReplyPool();
                try {
                    targetConnection.close();
                } catch (Exception e) {
                    log.debug("Error closing target JMS connection during reset: {}", e.getMessage());
                }
                targetConnection = null;
                if (targetFactory instanceof CachedJmsConnectionFactory cached) cached.resetConnection();
                log.info("Target JMS connection reset, will reconnect on next forward");
            }
        }
    }

    private ConnectionFactory getOrCreateFactory(
            JmsTargetConnectionService.ResolvedTarget resolved) throws Exception {
        // A null key with an injected factory is retained for existing isolated unit tests.
        if (targetFactory != null && activeTargetKey == null) {
            return targetFactory;
        }
        if (targetFactory == null || !resolved.cacheKey().equals(activeTargetKey)) {
            synchronized (this) {
                if (targetFactory == null || !resolved.cacheKey().equals(activeTargetKey)) {
                    closeActiveForSwitch();
                    targetFactory = createFactory(resolved.target());
                    activeTargetKey = resolved.cacheKey();
                    log.info("Selected outbound JMS connection: {}", resolved.name());
                }
            }
        }
        return targetFactory;
    }

    private synchronized Connection getConnection(ConnectionFactory factory, String expectedTargetKey)
            throws JMSException {
        boolean injectedLegacyFactory = activeTargetKey == null && targetFactory == factory;
        if (!injectedLegacyFactory && !expectedTargetKey.equals(activeTargetKey)) {
            throw new JMSException("Outbound JMS connection changed while forwarding; retry request");
        }
        if (targetConnection == null) {
            Connection conn = factory.createConnection();
            try {
                conn.start();
                targetConnection = conn;
                legacyReplyPool = (reuseReplyQueue && sessionCacheSize > 0)
                        ? new ReplyChannelPool(sessionCacheSize) : null;
            } catch (JMSException | RuntimeException e) {
                try {
                    conn.close();
                } catch (Exception closeError) {
                    log.debug("Error closing failed target JMS connection: {}",
                            closeError.getMessage());
                }
                throw e;
            }
        }
        return targetConnection;
    }

    public boolean hasActiveTarget() {
        return targetResolver.get().isPresent();
    }

    private ConnectionFactory createFactory(JmsProperties.Target target) throws Exception {
        String type = target.getType();
        JmsTargetFactoryProvider provider = factoryProviders.stream()
                .filter(p -> p.supports(type))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Unsupported JMS target type: " + type +
                        ". Supported: " + factoryProviders.stream()
                                .map(p -> p.getClass().getSimpleName())
                                .toList()));
        ConnectionFactory factory = boundedWaitsEnabled
                ? provider.createOutbound(target) : provider.create(target);
        return sessionCacheSize == 0 ? factory : new CachedJmsConnectionFactory(factory, sessionCacheSize);
    }

    private String exchange(String body, Message originalMessage, JmsProperties.Target target,
                            Connection connection, ReplyChannelPool replyPool,
                            Runnable retireConnection, Trace trace) throws JMSException {
        if (replyPool != null) {
            return exchangePooled(body, originalMessage, target, connection, replyPool, retireConnection, trace);
        }
        return exchangeUncached(body, originalMessage, target, connection, retireConnection, trace);
    }

    private String exchangePooled(String body, Message originalMessage, JmsProperties.Target target,
                                  Connection connection, ReplyChannelPool replyPool,
                                  Runnable retireConnection, Trace trace) throws JMSException {
        String targetQueue = target.getQueue();
        long timeoutMs = target.getTimeoutSeconds() * 1000L;
        ReplyChannel channel = replyPool.acquire(connection, trace);
        boolean reusable = false;
        try {
            Queue destQueue = channel.queueFor(targetQueue);
            trace.stage("CREATE_MESSAGE");
            TextMessage forwardMsg = channel.session.createTextMessage(body);
            forwardMsg.setJMSReplyTo(channel.replyQueue);
            if (originalMessage != null) {
                try {
                    forwardMsg.setJMSCorrelationID(originalMessage.getJMSMessageID());
                } catch (Exception e) {
                    log.debug("Failed to set JMSCorrelationID: {}", e.getMessage());
                }
            }
            trace.stage("SEND");
            channel.producer.send(destQueue, forwardMsg);
            JmsDiagnosticMetadata.outbound(trace, forwardMsg, channel.replyQueue);
            log.debug("Forwarded message to target queue: {}", targetQueue);
            trace.stage("RECEIVE_REPLY");
            long waitStarted = System.nanoTime();
            Message response = channel.consumer.receive(timeoutMs);
            long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted);
            if (response instanceof TextMessage textMessage) {
                JmsDiagnosticMetadata.reply(trace, response, waitMs);
                log.debug("Received response from target JMS");
                trace.stage("READ_REPLY");
                String replyText = textMessage.getText();
                reusable = true;
                return replyText;
            }
            if (metrics != null) {
                if (response == null) metrics.receiveTimedOut();
                else metrics.invalidReply();
            }
            if (response == null) {
                if (trace.enabled()) {
                    trace.event("REPLY_WAIT_END", "outcome", "NO_REPLY", "waitMs", waitMs,
                            "timeoutMs", timeoutMs, "possibleConsumerClose", waitMs < timeoutMs);
                } else {
                    log.warn("Target JMS receive returned no message (timeout or consumer closed)");
                }
            } else {
                JmsDiagnosticMetadata.reply(trace, response, waitMs);
                if (!trace.enabled()) log.warn("Target JMS returned a non-TextMessage reply");
            }
            return "<error>JMS response timeout</error>";
        } finally {
            if (reusable) {
                replyPool.release(channel, retireConnection, trace, metrics);
            } else {
                channel.close(retireConnection, trace, metrics);
            }
        }
    }

    private String exchangeUncached(String body, Message originalMessage, JmsProperties.Target target,
                                    Connection connection, Runnable retireConnection, Trace trace) throws JMSException {
        String targetQueue = target.getQueue();
        long timeoutMs = target.getTimeoutSeconds() * 1000L;
        trace.stage("CREATE_SESSION");
        try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            trace.stage("CREATE_QUEUE");
            Queue destQueue = session.createQueue(targetQueue);
            trace.stage("CREATE_REPLY_QUEUE");
            TemporaryQueue replyQueue = session.createTemporaryQueue();
            trace.stage("CREATE_PRODUCER");
            try (MessageProducer producer = session.createProducer(destQueue)) {
                trace.stage("CREATE_MESSAGE");
                TextMessage forwardMsg = session.createTextMessage(body);
                forwardMsg.setJMSReplyTo(replyQueue);
                try {
                    if (originalMessage == null) {
                        throw new IllegalStateException("Original JMS message unavailable");
                    }
                    forwardMsg.setJMSCorrelationID(originalMessage.getJMSMessageID());
                } catch (Exception e) {
                    log.debug("Failed to set JMSCorrelationID: {}", e.getMessage());
                }
                trace.stage("SEND");
                producer.send(forwardMsg);
                JmsDiagnosticMetadata.outbound(trace, forwardMsg, replyQueue);
                log.debug("Forwarded message to target queue: {}", targetQueue);
                trace.stage("CREATE_CONSUMER");
                try (MessageConsumer consumer = session.createConsumer(replyQueue)) {
                    trace.stage("RECEIVE_REPLY");
                    long waitStarted = System.nanoTime();
                    Message response = consumer.receive(timeoutMs);
                    long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted);
                    if (response instanceof TextMessage textMessage) {
                        JmsDiagnosticMetadata.reply(trace, response, waitMs);
                        log.debug("Received response from target JMS");
                        trace.stage("READ_REPLY");
                        return textMessage.getText();
                    }
                    if (metrics != null) {
                        if (response == null) metrics.receiveTimedOut();
                        else metrics.invalidReply();
                    }
                    if (response == null) {
                        trace.event("REPLY_WAIT_END", "outcome", "NO_REPLY", "waitMs", waitMs,
                                "timeoutMs", timeoutMs, "possibleConsumerClose", waitMs < timeoutMs);
                        if (!trace.enabled()) log.warn("Target JMS receive returned no message (timeout or consumer closed)");
                    } else {
                        JmsDiagnosticMetadata.reply(trace, response, waitMs);
                        if (!trace.enabled()) log.warn("Target JMS returned a non-TextMessage reply");
                    }
                    return "<error>JMS response timeout</error>";
                }
            } finally {
                // Temporary destinations live until the Connection closes, not the Session.
                // Close consumers first, then delete while the creating Session is still open.
                try {
                    replyQueue.delete();
                } catch (JMSException | RuntimeException e) {
                    trace.failure("TEMP_QUEUE_CLEANUP_FAILED", e);
                    if (metrics != null) metrics.cleanupFailed();
                    // Preserve the downstream result/original error. Retiring the connection
                    // releases orphan destinations; selected clients wait for other active uses.
                    if (!trace.enabled()) log.warn("Failed to delete temporary JMS reply queue; retiring connection: {}",
                            e.getMessage());
                    retireConnection.run();
                }
            }
        }
    }

    private void retireSelectedClient(String cacheKey, TargetClientUse client) {
        synchronized (selectedTargetClients) {
            // A late cleanup failure must not retire a replacement for the same profile.
            selectedTargetClients.remove(cacheKey, client.owner);
            client.owner.stopAccepting();
        }
        client.owner.retire();
    }

    private String exchangeSelected(String body, Message originalMessage,
                                    JmsTargetConnectionService.ResolvedTarget resolved, Trace trace) throws Exception {
        trace.stage("CONNECT");
        try (TargetClientUse client = acquireSelectedClient(resolved)) {
            try {
                Connection conn = client.connection();
                return exchange(body, originalMessage, resolved.target(), conn,
                        reuseReplyQueue ? client.replyPool(sessionCacheSize) : null,
                        () -> retireSelectedClient(resolved.cacheKey(), client), trace);
            } catch (JMSException e) {
                // Reset the actual failed client, not a newer replacement with the same cache key.
                retireSelectedClient(resolved.cacheKey(), client);
                throw e;
            }
        }
    }

    private TargetClientUse acquireSelectedClient(
            JmsTargetConnectionService.ResolvedTarget resolved) throws Exception {
        while (true) {
            TargetClient current = selectedTargetClients.get(resolved.cacheKey());
            TargetClientUse currentUse = current == null ? null : current.tryUse();
            if (currentUse != null) {
                return currentUse;
            }
            List<TargetClient> retired;
            TargetClientUse createdUse;
            synchronized (selectedTargetClients) {
                // Never take a published client's monitor or call a provider under this lock.
                // Its connection creation/close may wait for an unavailable broker.
                if (selectedTargetClients.get(resolved.cacheKey()) != current) {
                    continue;
                }
                retired = detachSupersededClients(resolved.cacheKey());
                if (current != null) {
                    current.stopAccepting();
                    retired.add(current);
                }
                TargetClient created = new TargetClient(() -> createFactory(resolved.target()));
                createdUse = created.tryUse(); // Not published yet; no other thread can hold this monitor.
                selectedTargetClients.put(resolved.cacheKey(), created);
            }
            retired.forEach(TargetClient::retire);
            log.info("Selected outbound JMS connection: {}", resolved.name());
            return createdUse;
        }
    }

    /** Called only with the map lock held; detaches clients without provider calls or client monitors. */
    private List<TargetClient> detachSupersededClients(String cacheKey) {
        int versionSeparator = cacheKey.lastIndexOf(':');
        if (versionSeparator <= 0) {
            return new ArrayList<>();
        }
        String profilePrefix = cacheKey.substring(0, versionSeparator + 1);
        return detachSelectedClients(profilePrefix, cacheKey);
    }

    private List<TargetClient> detachSelectedClients(String prefix, String keepKey) {
        List<TargetClient> detached = new ArrayList<>();
        selectedTargetClients.entrySet().removeIf(entry -> {
            boolean remove = entry.getKey().startsWith(prefix) && !entry.getKey().equals(keepKey);
            if (remove) {
                entry.getValue().stopAccepting();
                detached.add(entry.getValue());
            }
            return remove;
        });
        return detached;
    }

    /** Stops new work on a changed/deleted profile and closes it after active forwards finish. */
    public void evict(Long connectionId) {
        if (connectionId == null) {
            return;
        }
        String prefix = "db:" + connectionId + ":";
        List<TargetClient> retired;
        synchronized (selectedTargetClients) {
            retired = detachSelectedClients(prefix, null);
        }
        retired.forEach(TargetClient::retire);
    }

    @FunctionalInterface
    private interface FactorySupplier {
        ConnectionFactory create() throws Exception;
    }

    private static final class TargetClient {
        private final FactorySupplier factorySupplier;
        private ConnectionFactory factory;
        private Connection connection;
        private int users;
        private volatile boolean retired;
        private boolean closed;

        private TargetClient(FactorySupplier factorySupplier) {
            this.factorySupplier = factorySupplier;
        }

        /** Non-blocking admission stop, safe while holding the shared map lock. */
        private void stopAccepting() {
            retired = true;
        }

        private synchronized TargetClientUse tryUse() {
            if (retired || closed) {
                return null;
            }
            users++;
            return new TargetClientUse(this);
        }

        private synchronized Connection connection() throws Exception {
            if (closed) {
                throw new JMSException("Outbound JMS connection is no longer active");
            }
            if (factory == null) {
                factory = factorySupplier.create();
                if (factory instanceof CachedJmsConnectionFactory cached) {
                    // Configure the physical connection listener before Spring creates its proxy.
                    // Provider callbacks only stop admission; active users own resource cleanup.
                    cached.setExceptionListener(failure -> stopAccepting());
                }
            }
            if (connection == null) {
                Connection created = factory.createConnection();
                try {
                    if (!(factory instanceof CachedJmsConnectionFactory)) {
                        created.setExceptionListener(failure -> stopAccepting());
                    }
                    created.start();
                    connection = created;
                } catch (JMSException | RuntimeException e) {
                    try {
                        created.close();
                    } catch (Exception ignored) {
                        // Preserve the original connection failure.
                    }
                    throw e;
                }
            }
            return connection;
        }

        private volatile ReplyChannelPool replyPool;

        private synchronized ReplyChannelPool replyPool(int maxChannels) {
            if (maxChannels <= 0 || closed) {
                return null;
            }
            if (replyPool == null) {
                replyPool = new ReplyChannelPool(maxChannels);
            }
            return replyPool;
        }

        private synchronized void release() {
            users--;
            if (users < 0) {
                users++;
                throw new IllegalStateException("JMS client use released twice");
            }
            if (retired && users == 0) closeResources();
        }

        private synchronized void retire() {
            retired = true;
            if (users == 0) closeResources();
        }

        private synchronized void close() {
            retired = true;
            closeResources();
        }

        private void closeResources() {
            if (closed) return;
            closed = true;
            ReplyChannelPool pool = replyPool;
            replyPool = null;
            if (pool != null) {
                pool.closeAll();
            }
            if (connection != null) {
                try {
                    connection.close();
                } catch (Exception ignored) {
                    // Shutdown/reset must remain best-effort.
                }
                connection = null;
            }
            if (factory instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {
                    // Shutdown/reset must remain best-effort.
                }
            }
        }
    }

    private static final class TargetClientUse implements AutoCloseable {
        private final TargetClient owner;
        private boolean closed;

        private TargetClientUse(TargetClient owner) {
            this.owner = owner;
        }

        private Connection connection() throws Exception {
            return owner.connection();
        }

        private ReplyChannelPool replyPool(int maxChannels) {
            return owner.replyPool(maxChannels);
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            owner.release();
        }
    }

    /**
     * Bounded pool of single-flight request-reply channels (each holding a dedicated Session,
     * TemporaryQueue, unnamed MessageProducer, and MessageConsumer). Channels are only returned
     * after a normal reply; timeouts or errors immediately close and delete the TemporaryQueue so
     * late replies can never leak to subsequent callers.
     */
    private static final class ReplyChannelPool {
        private final int maxChannels;
        private final java.util.concurrent.ConcurrentLinkedDeque<ReplyChannel> idle =
                new java.util.concurrent.ConcurrentLinkedDeque<>();
        private final java.util.concurrent.atomic.AtomicInteger idleCount =
                new java.util.concurrent.atomic.AtomicInteger();
        private volatile boolean closed;

        private ReplyChannelPool(int maxChannels) {
            this.maxChannels = maxChannels;
        }

        private ReplyChannel acquire(Connection connection, Trace trace) throws JMSException {
            ReplyChannel cached = idle.pollFirst();
            if (cached != null) {
                idleCount.decrementAndGet();
                return cached;
            }
            return ReplyChannel.open(connection, trace);
        }

        private void release(ReplyChannel channel, Runnable retireConnection, Trace trace, JmsRuntimeMetrics metrics) {
            if (closed) {
                channel.close(retireConnection, trace, metrics);
                return;
            }
            if (idleCount.incrementAndGet() <= maxChannels) {
                idle.offerFirst(channel);
                if (closed) {
                    closeAll();
                }
            } else {
                idleCount.decrementAndGet();
                channel.close(retireConnection, trace, metrics);
            }
        }

        private void closeAll() {
            closed = true;
            ReplyChannel ch;
            while ((ch = idle.pollFirst()) != null) {
                idleCount.decrementAndGet();
                ch.closeQuietly();
            }
        }
    }

    private static final class ReplyChannel {
        private final Session session;
        private final TemporaryQueue replyQueue;
        private final MessageProducer producer;
        private final MessageConsumer consumer;
        private final java.util.HashMap<String, Queue> queues = new java.util.HashMap<>(4);

        private ReplyChannel(Session session, TemporaryQueue replyQueue,
                             MessageProducer producer, MessageConsumer consumer) {
            this.session = session;
            this.replyQueue = replyQueue;
            this.producer = producer;
            this.consumer = consumer;
        }

        private static ReplyChannel open(Connection connection, Trace trace) throws JMSException {
            trace.stage("CREATE_SESSION");
            Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
            TemporaryQueue replyQueue = null;
            MessageProducer producer = null;
            MessageConsumer consumer = null;
            try {
                trace.stage("CREATE_REPLY_QUEUE");
                replyQueue = session.createTemporaryQueue();
                trace.stage("CREATE_PRODUCER");
                producer = session.createProducer(null);
                trace.stage("CREATE_CONSUMER");
                consumer = session.createConsumer(replyQueue);
                return new ReplyChannel(session, replyQueue, producer, consumer);
            } catch (JMSException | RuntimeException e) {
                closeBestEffort(consumer, producer, replyQueue, session);
                throw e;
            }
        }

        private Queue queueFor(String targetQueue) throws JMSException {
            Queue q = queues.get(targetQueue);
            if (q == null) {
                q = session.createQueue(targetQueue);
                if (queues.size() < 64) {
                    queues.put(targetQueue, q);
                }
            }
            return q;
        }

        private void close(Runnable retireConnection, Trace trace, JmsRuntimeMetrics metrics) {
            try { consumer.close(); } catch (Exception e) { log.debug("Error closing pooled JMS consumer: {}", e.getMessage()); }
            try { producer.close(); } catch (Exception e) { log.debug("Error closing pooled JMS producer: {}", e.getMessage()); }
            try {
                replyQueue.delete();
            } catch (JMSException | RuntimeException e) {
                trace.failure("TEMP_QUEUE_CLEANUP_FAILED", e);
                if (metrics != null) metrics.cleanupFailed();
                if (!trace.enabled()) {
                    log.warn("Failed to delete temporary JMS reply queue; retiring connection: {}", e.getMessage());
                }
                retireConnection.run();
            } finally {
                try { session.close(); } catch (Exception e) { log.debug("Error closing pooled JMS session: {}", e.getMessage()); }
            }
        }

        private void closeQuietly() {
            closeBestEffort(consumer, producer, replyQueue, session);
        }

        private static void closeBestEffort(MessageConsumer consumer, MessageProducer producer,
                                            TemporaryQueue replyQueue, Session session) {
            if (consumer != null) { try { consumer.close(); } catch (Exception e) { log.debug("Error closing pooled JMS consumer: {}", e.getMessage()); } }
            if (producer != null) { try { producer.close(); } catch (Exception e) { log.debug("Error closing pooled JMS producer: {}", e.getMessage()); } }
            if (replyQueue != null) { try { replyQueue.delete(); } catch (Exception e) { log.debug("Error deleting pooled JMS reply queue: {}", e.getMessage()); } }
            if (session != null) { try { session.close(); } catch (Exception e) { log.debug("Error closing pooled JMS session: {}", e.getMessage()); } }
        }
    }

    private synchronized void closeActiveForSwitch() {
        closeLegacyReplyPool();
        if (targetConnection != null) {
            try {
                targetConnection.close();
            } catch (Exception e) {
                log.debug("Error closing previous target JMS connection: {}", e.getMessage());
            }
            targetConnection = null;
        }
        closeFactory();
        activeTargetKey = null;
    }

    private void closeFactory() {
        if (targetFactory instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.debug("Error closing target JMS factory: {}", e.getMessage());
            }
        }
        targetFactory = null;
    }

    private static Optional<JmsTargetConnectionService.ResolvedTarget> legacyTarget(
            JmsProperties properties) {
        JmsProperties.Target target = properties.getTarget();
        if (!target.isEnabled() || target.getServerUrl() == null || target.getServerUrl().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new JmsTargetConnectionService.ResolvedTarget(
                JmsTargetConnectionService.LEGACY_ID,
                JmsTargetConnectionService.configuredLegacyName(target, "Legacy application.yml"), target, true));
    }
}
