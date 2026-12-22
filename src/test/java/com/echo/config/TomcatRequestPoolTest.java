package com.echo.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TomcatRequestPoolTest {

    @Test
    void blockedRequestsLeaveTheOtherThreadsAvailableUpToTheLimit() throws Exception {
        try (var requests = new TomcatRequestPool(20)) {
            var slowClients = new CountDownLatch(19);
            var release = new CountDownLatch(1);
            for (int i = 0; i < 19; i++) {
                requests.pool().execute(() -> {
                    slowClients.countDown();
                    awaitQuietly(release);
                });
            }
            assertThat(slowClients.await(5, TimeUnit.SECONDS)).isTrue();

            var served = new CountDownLatch(100);
            for (int i = 0; i < 100; i++) requests.pool().execute(served::countDown);
            assertThat(served.await(5, TimeUnit.SECONDS)).as("one thread is still free").isTrue();

            var last = new CountDownLatch(1);
            requests.pool().execute(() -> {
                last.countDown();
                awaitQuietly(release);
            });
            assertThat(last.await(5, TimeUnit.SECONDS)).isTrue();
            var waiting = new CountDownLatch(1);
            requests.pool().execute(waiting::countDown);
            assertThat(waiting.await(300, TimeUnit.MILLISECONDS)).as("the limit is strict").isFalse();
            assertThat(requests.pool().getPoolSize()).isEqualTo(20);
            release.countDown();
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void workersUseTheApplicationClassLoaderAndEndWithThePool() throws Exception {
        var requests = new TomcatRequestPool(2);
        var worker = new Thread[1];
        var ran = new CountDownLatch(1);
        requests.pool().execute(() -> {
            worker[0] = Thread.currentThread();
            ran.countDown();
        });
        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(worker[0].getContextClassLoader()).isSameAs(Thread.currentThread().getContextClassLoader());
        assertThat(worker[0].getName()).startsWith("http-exec-");
        requests.close();
        await().atMost(Duration.ofSeconds(5)).until(() -> !worker[0].isAlive());
    }

    @Test
    void theLimitMustBePositive() {
        assertThatThrownBy(() -> new TomcatRequestPool(0)).hasMessageContaining("server.tomcat.threads.max");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
