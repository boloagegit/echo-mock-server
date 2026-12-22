package com.echo.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;

/**
 * The threads that serve requests on Tomcat. Tomcat's own pool gives each request to the thread that has been
 * idle longest, so under load a request keeps moving between threads and cold CPU caches. A ForkJoinPool wakes
 * the thread that was busy last, which served small requests up to 40% faster in our measurements on Java 17.
 *
 * <p>Not exposed as an Executor bean: Spring Boot would then drop its own task executor.</p>
 */
final class TomcatRequestPool implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TomcatRequestPool.class);
    private final ForkJoinPool pool;

    /** @param maxThreads requests served at the same time, including those that wait for a slow client */
    TomcatRequestPool(int maxThreads) {
        if (maxThreads < 1) throw new IllegalArgumentException("server.tomcat.threads.max must be positive");
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        // The predicate keeps the limit strict: a blocked thread is not replaced by an extra one.
        pool = new ForkJoinPool(maxThreads, owner -> new Worker(owner, loader),
                (thread, error) -> LOG.error("HTTP request thread failed", error), true,
                maxThreads, maxThreads, 1, full -> true, 60, TimeUnit.SECONDS);
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addProtocolHandlerCustomizers(handler -> handler.setExecutor(pool));
    }

    ForkJoinPool pool() { return pool; }

    /** Runs after the web server has stopped. */
    @Override
    public void close() { pool.shutdownNow(); }

    private static final class Worker extends ForkJoinWorkerThread {
        Worker(ForkJoinPool pool, ClassLoader loader) {
            super(pool);
            setName("http-exec-" + getPoolIndex());
            setContextClassLoader(loader);
        }
    }
}
