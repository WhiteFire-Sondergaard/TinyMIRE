package org.tinymire;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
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

    private final DatabaseWorld world;
    private final ScriptExecutionCoordinator coordinator;

    JavaScriptRuntime(DatabaseWorld world) {
        this(world, ServerConfig.ScriptConfig.defaults());
    }

    JavaScriptRuntime(DatabaseWorld world, ServerConfig.ScriptConfig config) {
        this(world, new ScriptExecutionCoordinator(config));
    }

    JavaScriptRuntime(DatabaseWorld world, ScriptExecutionCoordinator coordinator) {
        this.world = Objects.requireNonNull(world);
        this.coordinator = Objects.requireNonNull(coordinator);
    }

    Output execute(ExecutionContext execution) {
        return execute(execution, null);
    }

    Output execute(ExecutionContext template, World.ScriptInteraction interaction) {
        ExecutionContext execution = Objects.requireNonNull(template).forRun();
        Cancellation cancellation = new Cancellation();
        return coordinator.execute(() -> {
            try {
                return evaluate(execution, cancellation, interaction);
            } catch (RuntimeException | Error e) {
                if (cancellation.cancelled()
                        && !(e instanceof PolyglotException polyglot && polyglot.isCancelled())
                        && !(e instanceof ScriptExecutionCoordinator.DeadlineException)) {
                    LOG.log(Level.WARNING, "Script failed after cancellation", e);
                }
                throw e;
            }
        }, cancellation::cancel);
    }

    private Output evaluate(ExecutionContext execution, Cancellation cancellation, World.ScriptInteraction interaction) {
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
                throw new ScriptExecutionCoordinator.DeadlineException();
            }
            try {
                context.getBindings("js").putMember("world", new WorldAccess(world, execution, cancellation, interaction));
                context.eval("js", revision.source());
                try {
                    world.validateScriptAuthority(execution);
                } catch (SQLException e) {
                    LOG.log(Level.WARNING, "Unable to validate JavaScript execution authority", e);
                    if (interaction != null) interaction.databaseFailure();
                    throw new IllegalStateException("Unable to validate execution authority.", e);
                }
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

        private Property(DatabaseWorld.ScriptProperty property) {
            type = property.type().name();
            value = property.value();
        }
    }

    public static final class WorldAccess {
        private final DatabaseWorld world;
        private final ExecutionContext execution;
        private final Cancellation cancellation;
        private final World.ScriptInteraction interaction;

        private WorldAccess(DatabaseWorld world, ExecutionContext execution, Cancellation cancellation,
                World.ScriptInteraction interaction) {
            this.world = world;
            this.execution = execution;
            this.cancellation = cancellation;
            this.interaction = interaction;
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
                if (interaction != null) interaction.databaseFailure();
                throw new IllegalStateException("Unable to read property.", e);
            }
        }
    }
}
