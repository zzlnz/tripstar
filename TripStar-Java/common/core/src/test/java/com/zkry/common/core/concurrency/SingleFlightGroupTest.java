package com.zkry.common.core.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SingleFlightGroupTest {

    @Test
    void mergesConcurrentCallsForSameKeyIntoSingleExecution() throws Exception {
        SingleFlightGroup group = new SingleFlightGroup();
        AtomicInteger executions = new AtomicInteger();
        int concurrency = 32;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return group.execute("hot-key", () -> {
                        executions.incrementAndGet();
                        leaderEntered.countDown();
                        releaseLeader.await(5, TimeUnit.SECONDS);
                        return "fresh-value";
                    });
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(leaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // 给其余虚拟线程足够时间进入合并队列
            Thread.sleep(50);
            releaseLeader.countDown();

            for (Future<String> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo("fresh-value");
            }
        }

        assertThat(executions.get()).isEqualTo(1);
        assertThat(group.totalCalls()).isEqualTo(concurrency);
        assertThat(group.mergedCalls()).isEqualTo(concurrency - 1);
        assertThat(group.inFlightSize()).isZero();
    }

    @Test
    void doesNotPoisonSubsequentCallsAfterFailure() {
        SingleFlightGroup group = new SingleFlightGroup();
        assertThatThrownBy(() -> group.execute("fail-key", () -> {
            throw new IOException("upstream down");
        })).isInstanceOf(IOException.class).hasMessage("upstream down");

        assertThat(group.inFlightSize()).isZero();
        String recovered = group.executeUnchecked("fail-key", () -> "ok-now");
        assertThat(recovered).isEqualTo("ok-now");
    }

    @Test
    void interruptingLeaderCallerDoesNotPoisonConcurrentWaiter() throws Exception {
        SingleFlightGroup group = new SingleFlightGroup();
        CountDownLatch loaderStarted = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> leader = pool.submit(() -> group.execute("iso-key", () -> {
                executions.incrementAndGet();
                loaderStarted.countDown();
                releaseLoader.await(5, TimeUnit.SECONDS);
                return "healthy-result";
            }));
            assertThat(loaderStarted.await(5, TimeUnit.SECONDS)).isTrue();

            Future<String> waiter = pool.submit(() -> group.execute("iso-key", () -> {
                executions.incrementAndGet();
                return "should-not-run";
            }));
            Thread.sleep(40);
            // 中断首个调用方线程（模拟超时取消）
            leader.cancel(true);
            Thread.sleep(30);
            releaseLoader.countDown();

            assertThat(waiter.get(5, TimeUnit.SECONDS)).isEqualTo("healthy-result");
        }

        assertThat(executions.get()).isEqualTo(1);
        assertThat(group.inFlightSize()).isZero();
    }
}
