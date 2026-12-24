package com.zkry.common.core.concurrency;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 进程内请求合并器（Singleflight 模式），防止热点 key 过期或冷启动瞬间的并发缓存击穿。
 *
 * <p>同一 key 在回源执行期间，后续并发到达的请求直接共享同一个在途 {@link CompletableFuture}，
 * 回源仅执行一次；执行体运行在独立虚拟线程中，即便首个调用方因自身超时被中断，也不会连带打断
 * 其他健康等待者；执行完成（无论成功或异常）后立即从在途表移除，确保后续请求可正常刷新或重试。
 */
public final class SingleFlightGroup {

    private static final ExecutorService LOADER_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong totalCalls = new AtomicLong();
    private final AtomicLong mergedCalls = new AtomicLong();

    /**
     * 执行可抛受检异常的回源合并（适用于 HTTP / IO / 高德 API 等场景）。
     */
    @SuppressWarnings("unchecked")
    public <T> T execute(String key, CheckedSupplier<T> loader) throws Exception {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(loader, "loader must not be null");
        totalCalls.incrementAndGet();

        CompletableFuture<Object> created = new CompletableFuture<>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            mergedCalls.incrementAndGet();
            return (T) awaitChecked(existing);
        }

        // 在独立虚拟线程执行 loader，确保 leader 调用方被超时中断时不会把 InterruptedException 传播给其他健康 waiter。
        LOADER_EXECUTOR.execute(TripstarContextPropagation.wrap(() -> {
            try {
                T result = loader.get();
                created.complete(result);
            } catch (Throwable ex) {
                created.completeExceptionally(ex);
            } finally {
                inFlight.remove(key, created);
            }
        }));
        return (T) awaitChecked(created);
    }

    /**
     * 执行非受检异常的回源合并（适用于 DB / Service Lambda 场景）。
     */
    @SuppressWarnings("unchecked")
    public <T> T executeUnchecked(String key, Supplier<T> loader) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(loader, "loader must not be null");
        totalCalls.incrementAndGet();

        CompletableFuture<Object> created = new CompletableFuture<>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            mergedCalls.incrementAndGet();
            return (T) awaitUnchecked(existing);
        }

        LOADER_EXECUTOR.execute(TripstarContextPropagation.wrap(() -> {
            try {
                T result = loader.get();
                created.complete(result);
            } catch (Throwable ex) {
                created.completeExceptionally(ex);
            } finally {
                inFlight.remove(key, created);
            }
        }));
        return (T) awaitUnchecked(created);
    }

    public long totalCalls() {
        return totalCalls.get();
    }

    public long mergedCalls() {
        return mergedCalls.get();
    }

    public int inFlightSize() {
        return inFlight.size();
    }

    private Object awaitChecked(CompletableFuture<Object> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception e) {
                throw e;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }

    private Object awaitUnchecked(CompletableFuture<Object> future) {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CompletionException(ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new CompletionException(cause);
        }
    }
}
