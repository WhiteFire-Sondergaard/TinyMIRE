package org.tinymire;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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
        return execute(control -> operation.get(), cancel);
    }

    static final class Control {
        private long deadline;
        private long pausedAt;
        private long finishedAt;
        private boolean stopped;

        Control(int wallSeconds) {
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wallSeconds);
        }

        synchronized void beginInput() {
            long now = System.nanoTime();
            if (stopped || now - deadline >= 0) {
                throw new DeadlineException();
            }
            pausedAt = now;
            notifyAll();
        }

        synchronized void endInput() {
            if (pausedAt != 0) {
                deadline += System.nanoTime() - pausedAt;
                pausedAt = 0;
                notifyAll();
            }
        }
    }

    <T> T execute(Function<Control, T> operation, Runnable cancel) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(cancel);
        if (!slots.tryAcquire()) {
            throw new BusyException();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        Control control = new Control(wallSeconds);
        try {
            Thread.ofPlatform().daemon().name("script-execution").start(() -> {
                T value = null;
                Throwable failure = null;
                try {
                    value = operation.apply(control);
                } catch (RuntimeException | Error e) {
                    failure = e;
                } finally {
                    slots.release();
                }
                synchronized (control) {
                    control.finishedAt = System.nanoTime();
                    if (failure == null) {
                        result.complete(value);
                    } else {
                        result.completeExceptionally(failure);
                    }
                    control.notifyAll();
                }
            });
        } catch (RuntimeException | Error e) {
            slots.release();
            throw e;
        }
        try {
            boolean timedOut = false;
            synchronized (control) {
                while (!result.isDone()) {
                    if (control.pausedAt != 0) {
                        control.wait();
                    } else {
                        long remaining = control.deadline - System.nanoTime();
                        if (remaining <= 0) {
                            control.stopped = true;
                            timedOut = true;
                            break;
                        }
                        TimeUnit.NANOSECONDS.timedWait(control, remaining);
                    }
                }
                if (!timedOut && control.finishedAt - control.deadline >= 0) {
                    control.stopped = true;
                    timedOut = true;
                }
            }
            if (timedOut) {
                cancel.run();
                throw new DeadlineException();
            }
            return result.get();
        } catch (InterruptedException e) {
            synchronized (control) {
                control.stopped = true;
            }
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
