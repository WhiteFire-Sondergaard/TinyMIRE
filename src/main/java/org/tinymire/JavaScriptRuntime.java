package org.tinymire;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.SandboxPolicy;
import org.graalvm.polyglot.io.IOAccess;

final class JavaScriptRuntime {
    private static final Logger LOG = Logger.getLogger(JavaScriptRuntime.class.getName());

    record Output(String standard, String error) { }

    static final class BusyException extends RuntimeException { }
    static final class DeadlineException extends RuntimeException { }

    private final ExperimentalWorld world;
    private final ServerConfig.ScriptConfig config;
    private final Semaphore slots;

    JavaScriptRuntime(ExperimentalWorld world) {
        this(world, ServerConfig.ScriptConfig.defaults());
    }

    JavaScriptRuntime(ExperimentalWorld world, ServerConfig.ScriptConfig config) {
        this.world = Objects.requireNonNull(world);
        this.config = Objects.requireNonNull(config);
        this.slots = new Semaphore(config.maxConcurrent());
    }

    Output execute(ExecutionContext execution) {
        Objects.requireNonNull(execution);
        if (!slots.tryAcquire()) {
            throw new BusyException();
        }
        CompletableFuture<Output> result = new CompletableFuture<>();
        Cancellation cancellation = new Cancellation();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.wallSeconds());
        try {
            Thread.ofPlatform().daemon().name("script-execution").start(() -> {
                Output output = null;
                Throwable failure = null;
                try {
                    output = evaluate(execution, cancellation);
                } catch (RuntimeException | Error e) {
                    failure = e;
                    if (cancellation.cancelled()
                            && !(e instanceof PolyglotException polyglot && polyglot.isCancelled())
                            && !(e instanceof DeadlineException)) {
                        LOG.log(Level.WARNING, "Script failed after cancellation", e);
                    }
                } finally {
                    slots.release();
                }
                if (failure == null) {
                    result.complete(output);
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
            cancellation.cancel();
            throw new DeadlineException();
        } catch (InterruptedException e) {
            cancellation.cancel();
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

    private Output evaluate(ExecutionContext execution, Cancellation cancellation) {
        ExecutionContext.Revision revision = execution.frame().revision();
        if (revision.language() != World.ScriptLanguage.JS) {
            throw new IllegalArgumentException("The published revision is not JavaScript.");
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("js")
                .sandbox(SandboxPolicy.UNTRUSTED)
                .allowHostAccess(HostAccess.UNTRUSTED)
                .allowIO(IOAccess.NONE)
                .in(InputStream.nullInputStream())
                .out(output)
                .err(error)
                .option("engine.MaxIsolateMemory", "128MB")
                .option("sandbox.MaxHeapMemory", "16MB")
                .option("sandbox.MaxCPUTime", "1s")
                .option("sandbox.MaxStatements", "100000")
                .option("sandbox.MaxThreads", "1")
                .option("sandbox.MaxASTDepth", "100")
                .option("sandbox.MaxOutputStreamSize", "16KB")
                .option("sandbox.MaxErrorStreamSize", "16KB")
                .build()) {
            if (!cancellation.register(context)) {
                throw new DeadlineException();
            }
            try {
                context.getBindings("js").putMember("world", new WorldAccess(world, execution, cancellation));
                context.eval("js", revision.source());
                return new Output(output.toString(StandardCharsets.UTF_8), error.toString(StandardCharsets.UTF_8));
            } finally {
                cancellation.unregister();
            }
        }
    }

    private static final class Cancellation {
        private boolean cancelled;
        private Context context;

        synchronized boolean register(Context value) {
            if (cancelled) {
                return false;
            }
            context = value;
            return true;
        }

        synchronized void unregister() {
            context = null;
        }

        synchronized boolean cancelled() {
            return cancelled;
        }

        void cancel() {
            Context toClose;
            synchronized (this) {
                cancelled = true;
                toClose = context;
            }
            if (toClose != null) {
                Thread.ofPlatform().daemon().name("script-cancellation").start(() -> {
                    try {
                        toClose.close(true);
                    } catch (IllegalStateException e) {
                        LOG.log(Level.WARNING, "Unable to cancel script context", e);
                    } catch (PolyglotException e) {
                        LOG.log(Level.WARNING, "Script context cancellation failed", e);
                    }
                });
            }
        }
    }

    public static final class Property {
        @HostAccess.Export public final String type;
        @HostAccess.Export public final String value;

        private Property(ExperimentalWorld.ScriptProperty property) {
            type = property.type().name();
            value = property.value();
        }
    }

    public static final class WorldAccess {
        private final ExperimentalWorld world;
        private final ExecutionContext execution;
        private final Cancellation cancellation;

        private WorldAccess(ExperimentalWorld world, ExecutionContext execution, Cancellation cancellation) {
            this.world = world;
            this.execution = execution;
            this.cancellation = cancellation;
        }

        @HostAccess.Export
        public Property readProperty(String target, String path) {
            if (cancellation.cancelled()) {
                throw new IllegalStateException("Script execution cancelled.");
            }
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(path, "path");
            UUID id = UUID.fromString(target);
            if (!id.toString().equalsIgnoreCase(target)) {
                throw new IllegalArgumentException("Target must be a canonical UUID.");
            }
            try {
                return world.readScriptProperty(execution, id, path).map(Property::new).orElse(null);
            } catch (SQLException e) {
                LOG.log(Level.WARNING, "Unable to read script property", e);
                throw new IllegalStateException("Unable to read property.", e);
            }
        }
    }
}
