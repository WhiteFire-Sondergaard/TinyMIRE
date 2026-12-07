package org.tinymire;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

final class LuaRuntime {
    record Output(String standard, String error) { }
    static final class Aborted extends RuntimeException { }

    static final class Failure extends RuntimeException {
        private final boolean resourceLimit;

        Failure(String message, boolean resourceLimit) {
            super(message);
            this.resourceLimit = resourceLimit;
        }

        boolean resourceLimit() {
            return resourceLimit;
        }
    }

    private final ExperimentalWorld world;
    private final ScriptExecutionCoordinator coordinator;
    private final LuaNative nativeLibrary;

    LuaRuntime(ExperimentalWorld world, ScriptExecutionCoordinator coordinator, Path library) {
        this.world = Objects.requireNonNull(world);
        this.coordinator = Objects.requireNonNull(coordinator);
        nativeLibrary = new LuaNative(library);
    }

    void validatePublication(String source) {
        LuaNative.Cancellation cancellation = nativeLibrary.new Cancellation();
        LuaNative.Result result;
        try {
            result = coordinator.execute(() -> nativeLibrary.compile(source, cancellation), cancellation::cancel);
        } catch (ScriptExecutionCoordinator.BusyException e) {
            throw new IllegalArgumentException("Lua syntax check unavailable: script execution capacity is busy.", e);
        } catch (ScriptExecutionCoordinator.DeadlineException e) {
            throw new IllegalArgumentException("Lua syntax check timed out.", e);
        }
        switch (result.status()) {
            case LuaNative.OK -> { }
            case LuaNative.ERROR -> throw new IllegalArgumentException("Lua syntax error: " + result.message());
            case LuaNative.MEMORY -> throw new IllegalArgumentException(
                    "Lua syntax check failed due to insufficient memory: " + result.message());
            case LuaNative.CANCELLED -> throw new IllegalArgumentException("Lua syntax check was cancelled.");
            default -> throw new IllegalStateException("Unexpected Lua compilation status: " + result.status());
        }
    }

    Output execute(ExecutionContext execution) {
        return execute(execution, null);
    }

    Output execute(ExecutionContext execution, World.ScriptInteraction interaction) {
        return execute(execution, interaction, interaction == null ? null : interaction::databaseFailure);
    }

    Output execute(ExecutionContext execution, World.ScriptInteraction interaction, Runnable databaseFailure) {
        Objects.requireNonNull(execution);
        if (execution.frame().revision().language() != World.ScriptLanguage.LUA) {
            throw new IllegalArgumentException("The published revision is not Lua.");
        }
        LuaNative.Cancellation cancellation = nativeLibrary.new Cancellation();
        AtomicBoolean aborted = new AtomicBoolean();
        LuaNative.PropertyReader propertyReader = new LuaNative.PropertyReader() {
            @Override
            public Optional<ExperimentalWorld.ScriptProperty> read(UUID target, String path) throws SQLException {
                return world.readScriptProperty(execution, target, path);
            }

            @Override
            public Optional<ExperimentalWorld.EnvironmentProperty> readEnvironment(UUID target, String path)
                    throws SQLException {
                return world.readScriptEnvironmentProperty(execution, target, path);
            }

            @Override
            public Optional<ExperimentalWorld.ScriptProperty> inspect(UUID target, String path) throws SQLException {
                return world.inspectScriptProperty(execution, target, path);
            }

            @Override
            public boolean canWrite(UUID target, String path) throws SQLException {
                return world.canWriteScriptProperty(execution, target, path);
            }

            @Override
            public void mutate(UUID target, String path, PropertyCommand.Operation operation,
                    PropertyCommand.Type type, String value) throws SQLException {
                world.mutateScriptProperty(execution, target, path, operation, type, value);
            }

            @Override
            public ExperimentalWorld.ScriptProperty update(UUID target, String path,
                    ExperimentalWorld.AtomicPropertyOperation operation, PropertyCommand.Type type, String value)
                    throws SQLException {
                return world.updateScriptProperty(execution, target, path, operation, type, value);
            }

            @Override
            public int transfer(UUID source, UUID destination, String sourcePath, String destinationPath,
                    boolean pattern, boolean move) throws SQLException {
                return world.transferScriptProperties(execution, source, destination, sourcePath, destinationPath,
                        pattern, move);
            }

            @Override
            public String pronoun(UUID target, boolean substitution, String input) throws SQLException {
                return world.scriptPronoun(execution, target, substitution, input);
            }

            @Override
            public ExperimentalPropertyDirectories.Result directory(UUID target,
                    ExperimentalPropertyDirectories.Operation operation, String path, String pattern) throws SQLException {
                return world.queryScriptPropertyDirectory(execution, target, operation, path, pattern);
            }
        };
        return coordinator.execute(control -> {
            LuaNative.Result result = nativeLibrary.execute(execution.frame().revision().source(),
                    propertyReader, cancellation,
                    LuaNative.contextFields(execution), id -> world.readLuaLibrary(execution, id),
                    interaction == null ? null : output -> {
                        interaction.output(output);
                        control.beginInput();
                        try {
                            while (true) {
                                World.ScriptInput line = interaction.readLine();
                                if (line == null) {
                                    aborted.set(true);
                                    return null;
                                }
                                if (line.truncated() || line.rejected()) {
                                    interaction.output("Input rejected: line was truncated or contained unsupported characters.\n");
                                    continue;
                                }
                                if (line.text().equals("@q")) {
                                    aborted.set(true);
                                    return null;
                                }
                                return line.text();
                            }
                        } finally {
                            control.endInput();
                        }
                    }, (library, name, origin, types) -> world.matchScriptObject(execution, library, name, origin, types),
                    databaseFailure);
            if (aborted.get()) throw new Aborted();
            return switch (result.status()) {
                case LuaNative.OK -> new Output(result.output(), "");
                case LuaNative.MEMORY, LuaNative.BUDGET, LuaNative.OUTPUT_LIMIT ->
                        throw new Failure(result.message(), true);
                case LuaNative.ERROR, LuaNative.CANCELLED -> throw new Failure(result.message(), false);
                default -> throw new IllegalStateException("Unexpected Lua native status: " + result.status());
            };
        }, () -> {
            cancellation.cancel();
            if (interaction != null) interaction.cancel();
        });
    }
}
