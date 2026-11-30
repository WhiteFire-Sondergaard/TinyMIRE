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
import org.graalvm.polyglot.SandboxPolicy;
import org.graalvm.polyglot.io.IOAccess;

final class JavaScriptRuntime {
    private static final Logger LOG = Logger.getLogger(JavaScriptRuntime.class.getName());

    record Output(String standard, String error) { }

    private final ExperimentalWorld world;

    JavaScriptRuntime(ExperimentalWorld world) {
        this.world = Objects.requireNonNull(world);
    }

    Output execute(ExecutionContext execution) {
        Objects.requireNonNull(execution);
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
            context.getBindings("js").putMember("world", new WorldAccess(world, execution));
            context.eval("js", revision.source());
            return new Output(output.toString(StandardCharsets.UTF_8), error.toString(StandardCharsets.UTF_8));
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

        private WorldAccess(ExperimentalWorld world, ExecutionContext execution) {
            this.world = world;
            this.execution = execution;
        }

        @HostAccess.Export
        public Property readProperty(String target, String path) {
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
