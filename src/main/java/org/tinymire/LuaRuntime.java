package org.tinymire;

import java.nio.file.Path;
import java.util.Objects;

final class LuaRuntime {
    record Output(String standard, String error) { }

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

    Output execute(ExecutionContext execution) {
        Objects.requireNonNull(execution);
        if (execution.frame().revision().language() != World.ScriptLanguage.LUA) {
            throw new IllegalArgumentException("The published revision is not Lua.");
        }
        LuaNative.Cancellation cancellation = nativeLibrary.new Cancellation();
        return coordinator.execute(() -> {
            LuaNative.Result result = nativeLibrary.execute(execution.frame().revision().source(),
                    (target, path) -> world.readScriptProperty(execution, target, path), cancellation,
                    LuaNative.contextFields(execution), id -> world.readLuaLibrary(execution, id));
            return switch (result.status()) {
                case LuaNative.OK -> new Output(result.output(), "");
                case LuaNative.MEMORY, LuaNative.BUDGET, LuaNative.OUTPUT_LIMIT ->
                        throw new Failure(result.message(), true);
                case LuaNative.ERROR, LuaNative.CANCELLED -> throw new Failure(result.message(), false);
                default -> throw new IllegalStateException("Unexpected Lua native status: " + result.status());
            };
        }, cancellation::cancel);
    }
}
