package com.zkry.common.core.concurrency;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基于 Java 21 虚拟线程的轻量结构化并发执行器（无需开启 preview 特性）。
 *
 * <p>核心能力：
 * 1. 通过 {@code try (ParallelTaskRunner runner = ParallelTaskRunner.open())} 约束子任务作用域，
 *    退出作用域时自动取消未完成子任务，避免孤儿虚拟线程泄漏与外部配额浪费；
 * 2. 支持为每个工具/数据源配置独立超时与独立降级值，任意一路慢响应或异常绝不拖垮其他并行分支；
 * 3. 记录各子任务耗时、超时与失败状态，方便日志输出与后续可观测性接入。
 */
public final class ParallelTaskRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ParallelTaskRunner.class);

    private static final ScheduledExecutorService TIMEOUT_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tripstar-parallel-timeout");
        t.setDaemon(true);
        return t;
    });

    private final String scopeName;
    private final ExecutorService executor;
    private final List<TaskHandle<?>> handles = new ArrayList<>();
    private final List<Future<?>> submittedFutures = new ArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private ParallelTaskRunner(String scopeName) {
        this.scopeName = scopeName == null || scopeName.isBlank() ? "parallel" : scopeName;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public static ParallelTaskRunner open(String scopeName) {
        return new ParallelTaskRunner(scopeName);
    }

    /**
     * 提交带独立超时与降级兜底的并行子任务（异常与超时均收敛为 fallback，不中断兄弟任务）。
     */
    public <T> TaskHandle<T> submit(String taskName, Duration timeout, Supplier<T> task, T fallback) {
        return submitInternal(taskName, timeout, task, true, fallback);
    }

    /**
     * 提交关键子任务（超时或异常时透传抛出，用于必须成功的主链路任务）。
     */
    public <T> TaskHandle<T> submitRequired(String taskName, Duration timeout, Supplier<T> task) {
        return submitInternal(taskName, timeout, task, false, null);
    }

    /**
     * 提交无返回值且带独立超时的后台预热任务（失败/超时静默降级）。
     */
    public TaskHandle<Void> submitRunnable(String taskName, Duration timeout, Runnable task) {
        Objects.requireNonNull(task, "task must not be null");
        return submit(taskName, timeout, () -> {
            task.run();
            return null;
        }, null);
    }

    private <T> TaskHandle<T> submitInternal(
        String taskName,
        Duration timeout,
        Supplier<T> task,
        boolean hasFallback,
        T fallback
    ) {
        Objects.requireNonNull(task, "task must not be null");
        String safeName = taskName == null || taskName.isBlank() ? "task" : taskName;
        long timeoutMs = timeout == null ? 0L : Math.max(0L, timeout.toMillis());
        long startedAt = System.currentTimeMillis();

        CompletableFuture<TaskOutcome<T>> outcomeFuture = new CompletableFuture<>();
        Future<?> workerFuture = executor.submit(TripstarContextPropagation.wrap(() -> {
            try {
                T value = task.get();
                long elapsed = System.currentTimeMillis() - startedAt;
                outcomeFuture.complete(TaskOutcome.success(safeName, value, elapsed));
            } catch (Throwable ex) {
                long elapsed = System.currentTimeMillis() - startedAt;
                if (hasFallback) {
                    if (isInterruption(ex)) {
                        log.debug("[Parallel][{}] 子任务被取消/中断 task={} elapsedMs={}", scopeName, safeName, elapsed);
                    } else {
                        log.warn("[Parallel][{}] 子任务失败已降级 task={} elapsedMs={} reason={}",
                            scopeName, safeName, elapsed, ex.getMessage());
                    }
                    outcomeFuture.complete(TaskOutcome.failed(safeName, fallback, elapsed, ex.getMessage()));
                } else {
                    outcomeFuture.completeExceptionally(ex);
                }
            }
        }));

        ScheduledFuture<?> timeoutGuard = null;
        if (timeoutMs > 0) {
            timeoutGuard = TIMEOUT_SCHEDULER.schedule(() -> {
                if (outcomeFuture.isDone()) {
                    return;
                }
                long elapsed = System.currentTimeMillis() - startedAt;
                boolean won;
                if (hasFallback) {
                    won = outcomeFuture.complete(TaskOutcome.timedOut(safeName, fallback, elapsed));
                    if (won) {
                        log.warn("[Parallel][{}] 子任务超时已降级 task={} timeoutMs={} elapsedMs={}",
                            scopeName, safeName, timeoutMs, elapsed);
                    }
                } else {
                    won = outcomeFuture.completeExceptionally(
                        new TimeoutException("task=" + safeName + " timed out after " + timeoutMs + "ms"));
                }
                if (won) {
                    workerFuture.cancel(true);
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
        }

        if (timeoutGuard != null) {
            ScheduledFuture<?> guardRef = timeoutGuard;
            outcomeFuture.whenComplete((r, err) -> guardRef.cancel(false));
        }

        TaskHandle<T> handle = new TaskHandle<>(safeName, outcomeFuture, workerFuture);
        synchronized (handles) {
            handles.add(handle);
            submittedFutures.add(workerFuture);
        }
        return handle;
    }

    /**
     * 取消当前作用域内尚未完成的全部子任务。
     */
    public void cancelAll() {
        synchronized (handles) {
            for (Future<?> f : submittedFutures) {
                f.cancel(true);
            }
        }
    }

    /**
     * 汇总已完成子任务的耗时与降级摘要（用于结构化日志）。
     */
    public String summary() {
        synchronized (handles) {
            return handles.stream()
                .map(TaskHandle::formatStatus)
                .collect(Collectors.joining(", "));
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cancelAll();
            executor.shutdownNow();
        }
    }

    private static boolean isInterruption(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof InterruptedException) {
                return true;
            }
            cur = cur.getCause();
        }
        return Thread.currentThread().isInterrupted();
    }

    public record TaskOutcome<T>(
        String taskName,
        T value,
        long elapsedMs,
        boolean timedOut,
        boolean failed,
        String errorMessage
    ) {
        static <T> TaskOutcome<T> success(String taskName, T value, long elapsedMs) {
            return new TaskOutcome<>(taskName, value, elapsedMs, false, false, "");
        }

        static <T> TaskOutcome<T> timedOut(String taskName, T fallback, long elapsedMs) {
            return new TaskOutcome<>(taskName, fallback, elapsedMs, true, false, "timeout");
        }

        static <T> TaskOutcome<T> failed(String taskName, T fallback, long elapsedMs, String error) {
            return new TaskOutcome<>(taskName, fallback, elapsedMs, false, true, error == null ? "" : error);
        }
    }

    public static final class TaskHandle<T> {
        private final String taskName;
        private final CompletableFuture<TaskOutcome<T>> outcomeFuture;
        private final Future<?> workerFuture;

        private TaskHandle(String taskName, CompletableFuture<TaskOutcome<T>> outcomeFuture, Future<?> workerFuture) {
            this.taskName = taskName;
            this.outcomeFuture = outcomeFuture;
            this.workerFuture = workerFuture;
        }

        public T await() {
            return awaitOutcome().value();
        }

        public TaskOutcome<T> awaitOutcome() {
            try {
                return outcomeFuture.join();
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw ex;
            }
        }

        public void cancel() {
            workerFuture.cancel(true);
        }

        private String formatStatus() {
            if (!outcomeFuture.isDone()) {
                return taskName + "=running";
            }
            if (outcomeFuture.isCompletedExceptionally()) {
                return taskName + "=error";
            }
            TaskOutcome<T> o = outcomeFuture.getNow(null);
            if (o == null) {
                return taskName + "=unknown";
            }
            String state = o.timedOut() ? "timeout" : (o.failed() ? "fallback" : "ok");
            return taskName + "=" + o.elapsedMs() + "ms(" + state + ")";
        }
    }
}
