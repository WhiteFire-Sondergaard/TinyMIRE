package org.tinymire;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

final class LuaRuntime {
    private static final Logger LOG = Logger.getLogger(LuaRuntime.class.getName());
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

    private final DatabaseWorld world;
    private final ScriptExecutionCoordinator coordinator;
    private final LuaNative nativeLibrary;

    LuaRuntime(DatabaseWorld world, ScriptExecutionCoordinator coordinator, Path library) {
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

    Output execute(ExecutionContext template, World.ScriptInteraction interaction, Runnable databaseFailure) {
        ExecutionContext execution = Objects.requireNonNull(template).forRun();
        if (execution.frame().revision().language() != World.ScriptLanguage.LUA) {
            throw new IllegalArgumentException("The published revision is not Lua.");
        }
        LuaNative.Cancellation cancellation = nativeLibrary.new Cancellation();
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicReference<SQLException> inputAuthorityFailure = new AtomicReference<>();
        LuaNative.PropertyReader propertyReader = new LuaNative.PropertyReader() {
            @Override
            public Optional<DatabaseWorld.ScriptProperty> read(UUID target, String path) throws SQLException {
                return world.readScriptProperty(execution, target, path);
            }

            @Override
            public Optional<DatabaseWorld.EnvironmentProperty> readEnvironment(UUID target, String path)
                    throws SQLException {
                return world.readScriptEnvironmentProperty(execution, target, path);
            }

            @Override
            public Optional<DatabaseWorld.ScriptProperty> inspect(UUID target, String path) throws SQLException {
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
            public DatabaseWorld.ScriptProperty update(UUID target, String path,
                    DatabaseWorld.AtomicPropertyOperation operation, PropertyCommand.Type type, String value)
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
            public Optional<DatabaseWorld.ScriptProperty> objectInformation(UUID target,
                    ObjectInformation.Operation operation) throws SQLException {
                return world.readScriptObjectInformation(execution, target, operation);
            }

            @Override
            public PropertyDirectories.Result directory(UUID target,
                    PropertyDirectories.Operation operation, String path, String pattern) throws SQLException {
                return world.queryScriptPropertyDirectory(execution, target, operation, path, pattern);
            }
        };
        return coordinator.execute(control -> {
            boolean locationVisible;
            try {
                locationVisible = world.scriptContextLocationVisible(execution);
            } catch (ScriptPermissionException e) {
                throw new Failure(e.getMessage(), false);
            } catch (SQLException e) {
                LOG.log(Level.WARNING, "Unable to evaluate Lua invocation location", e);
                if (databaseFailure != null) databaseFailure.run();
                throw new Failure("Unable to evaluate invocation context.", false);
            }
            LuaNative.Result result = nativeLibrary.execute(execution.frame().revision().source(),
                    propertyReader, cancellation,
                    LuaNative.contextFields(execution, locationVisible), id -> world.readLuaLibrary(execution, id),
                    interaction == null ? null : output -> {
                        validateInputAuthority(execution, inputAuthorityFailure);
                        interaction.output(output);
                        control.beginInput();
                        try {
                            while (true) {
                                World.ScriptInput line = interaction.readLine();
                                validateInputAuthority(execution, inputAuthorityFailure);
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
            if (inputAuthorityFailure.get() != null) {
                LOG.log(Level.WARNING, "Unable to validate Lua input authority", inputAuthorityFailure.get());
                if (databaseFailure != null) databaseFailure.run();
                throw new Failure("Unable to validate execution authority.", false);
            }
            if (aborted.get()) throw new Aborted();
            try {
                world.validateScriptAuthority(execution);
            } catch (ScriptPermissionException e) {
                throw new Failure(e.getMessage(), false);
            } catch (SQLException e) {
                LOG.log(Level.WARNING, "Unable to validate Lua execution authority", e);
                if (databaseFailure != null) databaseFailure.run();
                throw new Failure("Unable to validate execution authority.", false);
            }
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

    private void validateInputAuthority(ExecutionContext execution, AtomicReference<SQLException> failure)
            throws SQLException {
        try {
            world.validateScriptAuthority(execution);
        } catch (SQLException e) {
            failure.compareAndSet(null, e);
            execution.invalidateAuthority();
            throw e;
        }
    }
}
