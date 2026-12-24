package com.zkry.common.core.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ParallelTaskRunnerTest {

    @Test
    void enforcesPerTaskIndependentTimeoutWithoutBlockingFastTasks() {
        long start = System.currentTimeMillis();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("test-independent-timeout")) {
            var fastWeather = runner.submit("weather", Duration.ofMillis(600), () -> {
                sleepQuietly(60);
                return "晴 22°C";
            }, "天气未知");

            var slowTicket = runner.submit("ticket", Duration.ofMillis(200), () -> {
                sleepQuietly(1500);
                return "¥120";
            }, "票价未知");

            var failingRoute = runner.submit("route", Duration.ofMillis(600), () -> {
                throw new IllegalStateException("高德限流");
            }, "估算路线");

            var weatherOut = fastWeather.awaitOutcome();
            var ticketOut = slowTicket.awaitOutcome();
            var routeOut = failingRoute.awaitOutcome();

            assertThat(weatherOut.value()).isEqualTo("晴 22°C");
            assertThat(weatherOut.timedOut()).isFalse();
            assertThat(weatherOut.failed()).isFalse();

            assertThat(ticketOut.value()).isEqualTo("票价未知");
            assertThat(ticketOut.timedOut()).isTrue();

            assertThat(routeOut.value()).isEqualTo("估算路线");
            assertThat(routeOut.failed()).isTrue();
            assertThat(runner.summary()).contains("weather=", "ticket=", "route=");
        }
        long elapsed = System.currentTimeMillis() - start;
        // 3 个并行任务（60ms + 超时200ms + 立即失败）总耗时应远小于串行累加
        assertThat(elapsed).isLessThan(900);
    }

    @Test
    void cancelsRunningSubtasksWhenScopeCloses() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        CountDownLatch exited = new CountDownLatch(1);

        try (ParallelTaskRunner runner = ParallelTaskRunner.open("test-cancel")) {
            runner.submitRunnable("long-job", Duration.ofSeconds(10), () -> {
                started.countDown();
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                } finally {
                    exited.countDown();
                }
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted.get()).isTrue();
    }

    @Test
    void requiredTaskPropagatesTimeoutException() {
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("test-required")) {
            var required = runner.submitRequired("core", Duration.ofMillis(120), () -> {
                sleepQuietly(1000);
                return "never";
            });
            assertThatThrownBy(required::await)
                .isInstanceOf(CompletionException.class);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
