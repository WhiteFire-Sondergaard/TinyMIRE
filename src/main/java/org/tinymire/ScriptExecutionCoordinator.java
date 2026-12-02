package org.tinymire;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

final class ScriptExecutionCoordinator {
    static final class BusyException extends RuntimeException { }
    static final class DeadlineException extends RuntimeException { }

    private final Semaphore slots;
    private final int wallSeconds;

    ScriptExecutionCoordinator(ServerConfig.ScriptConfig config) {
        Objects.requireNonNull(config);
        slots = new Semaphore(config.maxConcurrent());
        wallSeconds = config.wallSeconds();
    }

    <T> T execute(Supplier<T> operation, Runnable cancel) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(cancel);
        if (!slots.tryAcquire()) {
            throw new BusyException();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wallSeconds);
        try {
            Thread.ofPlatform().daemon().name("script-execution").start(() -> {
                T value = null;
                Throwable failure = null;
                try {
                    value = operation.get();
                } catch (RuntimeException | Error e) {
                    failure = e;
                } finally {
                    slots.release();
                }
                if (failure == null) {
                    result.complete(value);
                } else {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException | Error e) {
            slots.release();
            throw e;
        }
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException();
            }
            return result.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            cancel.run();
            throw new DeadlineException();
        } catch (InterruptedException e) {
            cancel.run();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Script execution interrupted.", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Unexpected script execution failure.", e.getCause());
        }
    }
}
