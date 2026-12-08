package org.tinymire;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

final class LuaNative {
    private static final Logger LOG = Logger.getLogger(LuaNative.class.getName());
    private static final int MEMORY_LIMIT = 8 * 1024 * 1024;
    private static final long WORK_BUDGET = 500_000;
    private static final int PROPERTY_FOUND = 0;
    private static final int PROPERTY_MISSING = 1;
    private static final int PROPERTY_DENIED = 2;
    private static final int PROPERTY_FAILED = 3;
    private static final int PROPERTY_LIMIT = 4;
    private static final int PROPERTY_INVALID = 5;
    private static final int PROPERTY_CONFLICT = 6;
    private static final int MODULE_FOUND = 0;
    private static final int MODULE_UNAVAILABLE = 1;
    private static final int MODULE_FAILED = 2;
    static final int OK = 0;
    static final int ERROR = 1;
    static final int MEMORY = 2;
    static final int BUDGET = 3;
    static final int CANCELLED = 4;
    static final int OUTPUT_LIMIT = 5;

    private static final MemoryLayout PROPERTY = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("type"), ValueLayout.JAVA_LONG.withName("typeLength"),
            ValueLayout.ADDRESS.withName("value"), ValueLayout.JAVA_LONG.withName("valueLength"));
    private static final long TYPE_OFFSET = PROPERTY.byteOffset(MemoryLayout.PathElement.groupElement("type"));
    private static final long TYPE_LENGTH_OFFSET = PROPERTY.byteOffset(MemoryLayout.PathElement.groupElement("typeLength"));
    private static final long VALUE_OFFSET = PROPERTY.byteOffset(MemoryLayout.PathElement.groupElement("value"));
    private static final long VALUE_LENGTH_OFFSET = PROPERTY.byteOffset(MemoryLayout.PathElement.groupElement("valueLength"));
    private static final MemoryLayout ENVIRONMENT_PROPERTY = MemoryLayout.structLayout(
            PROPERTY.withName("property"), ValueLayout.ADDRESS.withName("source"),
            ValueLayout.JAVA_LONG.withName("sourceLength"));
    private static final long ENVIRONMENT_SOURCE = ENVIRONMENT_PROPERTY.byteOffset(
            MemoryLayout.PathElement.groupElement("source"));
    private static final long ENVIRONMENT_SOURCE_LENGTH = ENVIRONMENT_PROPERTY.byteOffset(
            MemoryLayout.PathElement.groupElement("sourceLength"));
    private static final MemoryLayout CONTEXT_FIELD = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("path"), ValueLayout.ADDRESS.withName("value"),
            ValueLayout.JAVA_LONG.withName("length"), ValueLayout.JAVA_INT.withName("type"),
            ValueLayout.JAVA_INT.withName("status"));
    private static final long CONTEXT_PATH = CONTEXT_FIELD.byteOffset(MemoryLayout.PathElement.groupElement("path"));
    private static final long CONTEXT_VALUE = CONTEXT_FIELD.byteOffset(MemoryLayout.PathElement.groupElement("value"));
    private static final long CONTEXT_LENGTH = CONTEXT_FIELD.byteOffset(MemoryLayout.PathElement.groupElement("length"));
    private static final long CONTEXT_TYPE = CONTEXT_FIELD.byteOffset(MemoryLayout.PathElement.groupElement("type"));
    private static final long CONTEXT_STATUS = CONTEXT_FIELD.byteOffset(MemoryLayout.PathElement.groupElement("status"));
    private static final FunctionDescriptor READER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
    private static final FunctionDescriptor WRITER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
    private static final FunctionDescriptor ATOMIC = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
    private static final FunctionDescriptor TRANSFER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS);
    private static final FunctionDescriptor DIRECTORY = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS);
    private static final MemoryLayout MODULE = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("source"), ValueLayout.JAVA_LONG.withName("length"));
    private static final long MODULE_SOURCE = MODULE.byteOffset(MemoryLayout.PathElement.groupElement("source"));
    private static final long MODULE_LENGTH = MODULE.byteOffset(MemoryLayout.PathElement.groupElement("length"));
    private static final FunctionDescriptor MODULE_READER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
    private static final FunctionDescriptor INPUT_READER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
    private static final FunctionDescriptor MATCHER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS);

    @FunctionalInterface
    interface PropertyReader {
        Optional<DatabaseWorld.ScriptProperty> read(UUID target, String path) throws SQLException;

        default Optional<DatabaseWorld.EnvironmentProperty> readEnvironment(UUID target, String path)
                throws SQLException {
            throw new SQLException("Environment lookup unavailable.");
        }

        default Optional<DatabaseWorld.ScriptProperty> inspect(UUID target, String path) throws SQLException {
            return read(target, path);
        }

        default boolean canWrite(UUID target, String path) throws SQLException {
            throw new SQLException("Property writes unavailable.");
        }

        default void mutate(UUID target, String path, PropertyCommand.Operation operation,
                PropertyCommand.Type type, String value) throws SQLException {
            throw new SQLException("Property writes unavailable.");
        }

        default DatabaseWorld.ScriptProperty update(UUID target, String path,
                DatabaseWorld.AtomicPropertyOperation operation, PropertyCommand.Type type, String value)
                throws SQLException {
            throw new SQLException("Atomic property updates unavailable.");
        }

        default int transfer(UUID source, UUID destination, String sourcePath, String destinationPath,
                boolean pattern, boolean move) throws SQLException {
            throw new SQLException("Property transfers unavailable.");
        }

        default String pronoun(UUID target, boolean substitution, String input) throws SQLException {
            throw new SQLException("Pronoun service unavailable.");
        }

        default Optional<DatabaseWorld.ScriptProperty> objectInformation(UUID target,
                ObjectInformation.Operation operation) throws SQLException {
            throw new SQLException("Object information unavailable.");
        }

        default PropertyDirectories.Result directory(UUID target,
                PropertyDirectories.Operation operation, String path, String pattern) throws SQLException {
            throw new SQLException("Property directory queries unavailable.");
        }
    }

    @FunctionalInterface
    interface ModuleReader {
        Optional<String> read(UUID script) throws SQLException;
    }

    @FunctionalInterface
    interface InputReader {
        String read(String output) throws Exception;
    }

    @FunctionalInterface
    interface Matcher {
        ObjectExamination.Target match(boolean library, String name, UUID origin, Set<World.ObjectType> types)
                throws SQLException;
    }

    record Result(int status, String output, String message) { }
    enum ContextType {
        STRING(0), HANDLE(1), BOOLEAN(2);
        final int nativeValue;
        ContextType(int nativeValue) { this.nativeValue = nativeValue; }
    }
    enum ContextStatus {
        AVAILABLE(0), NOT_APPLICABLE(1), UNAVAILABLE(2), WITHHELD(3);
        final int nativeValue;
        ContextStatus(int nativeValue) { this.nativeValue = nativeValue; }
    }
    record ContextField(String path, String value, ContextType type, ContextStatus status) { }

    private final Linker linker;
    private final MethodHandle create;
    private final MethodHandle setReader;
    private final MethodHandle setObjectReader;
    private final MethodHandle setEnvironmentReader;
    private final MethodHandle setWriter;
    private final MethodHandle setAtomic;
    private final MethodHandle setTransfer;
    private final MethodHandle setDirectory;
    private final MethodHandle setPronoun;
    private final MethodHandle setModuleReader;
    private final MethodHandle setMatcher;
    private final MethodHandle setInputReader;
    private final MethodHandle setContext;
    private final MethodHandle run;
    private final MethodHandle compile;
    private final MethodHandle cancel;
    private final MethodHandle output;
    private final MethodHandle message;
    private final MethodHandle close;

    LuaNative(Path path) {
        String os = System.getProperty("os.name");
        String arch = System.getProperty("os.arch");
        if (!os.equals("Linux") || !(arch.equals("amd64") || arch.equals("x86_64"))) {
            throw new IllegalArgumentException("Lua is supported only on Linux x86-64.");
        }
        try {
            linker = Linker.nativeLinker();
            SymbolLookup library = SymbolLookup.libraryLookup(path.toAbsolutePath(), Arena.global());
            create = downcall(library, "tinymire_lua_create", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
            setReader = downcall(library, "tinymire_lua_set_property_reader_v2", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setObjectReader = downcall(library, "tinymire_lua_set_object_reader", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setEnvironmentReader = downcall(library, "tinymire_lua_set_environment_reader",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setWriter = downcall(library, "tinymire_lua_set_property_writer", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setAtomic = downcall(library, "tinymire_lua_set_property_atomic", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setTransfer = downcall(library, "tinymire_lua_set_property_transfer", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setDirectory = downcall(library, "tinymire_lua_set_property_directory", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setPronoun = downcall(library, "tinymire_lua_set_pronoun", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setModuleReader = downcall(library, "tinymire_lua_set_module_reader", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setMatcher = downcall(library, "tinymire_lua_set_matcher_v3", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setInputReader = downcall(library, "tinymire_lua_set_input_reader", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            setContext = downcall(library, "tinymire_lua_set_context", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            run = downcall(library, "tinymire_lua_run_v2", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            compile = downcall(library, "tinymire_lua_compile", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            cancel = downcall(library, "tinymire_lua_cancel", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            output = downcall(library, "tinymire_lua_output", FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            message = downcall(library, "tinymire_lua_message", FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            close = downcall(library, "tinymire_lua_close", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        } catch (IllegalArgumentException | IllegalCallerException e) {
            throw new IllegalArgumentException("Unable to load Lua native library " + path, e);
        }
    }

    private MethodHandle downcall(SymbolLookup library, String name, FunctionDescriptor descriptor) {
        MemorySegment symbol = library.find(name)
                .orElseThrow(() -> new IllegalArgumentException("Lua native library is missing " + name));
        return linker.downcallHandle(symbol, descriptor);
    }

    Result compile(String source, Cancellation cancellation) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment resultPointer = arena.allocate(ValueLayout.ADDRESS);
            int createStatus;
            try {
                createStatus = (int) create.invokeExact((long) MEMORY_LIMIT, WORK_BUDGET, resultPointer);
            } catch (Throwable e) {
                throw nativeFailure(e);
            }
            if (createStatus != OK) {
                return new Result(createStatus, "", "Unable to create Lua state.");
            }
            MemorySegment state = resultPointer.get(ValueLayout.ADDRESS, 0);
            try {
                if (!cancellation.register(state)) {
                    return new Result(CANCELLED, "", "Lua compilation cancelled.");
                }
                try {
                    byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
                    MemorySegment text = arena.allocate(Math.max(1, bytes.length), 1);
                    MemorySegment.copy(bytes, 0, text, ValueLayout.JAVA_BYTE, 0, bytes.length);
                    int status;
                    try {
                        status = (int) compile.invokeExact(state, text, (long) bytes.length);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    return new Result(status, "", readBytes(arena, state, message, 128 * 1024));
                } finally {
                    cancellation.unregister();
                }
            } finally {
                try {
                    close.invokeExact(state);
                } catch (Throwable e) {
                    throw nativeFailure(e);
                }
            }
        }
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation) {
        return execute(source, reader, cancellation, List.of());
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation, List<ContextField> fields) {
        return execute(source, reader, cancellation, fields, null);
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation, List<ContextField> fields,
            ModuleReader moduleReader) {
        return execute(source, reader, cancellation, fields, moduleReader, null);
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation, List<ContextField> fields,
            ModuleReader moduleReader, InputReader inputReader) {
        return execute(source, reader, cancellation, fields, moduleReader, inputReader, null);
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation, List<ContextField> fields,
            ModuleReader moduleReader, InputReader inputReader, Matcher matcher) {
        return execute(source, reader, cancellation, fields, moduleReader, inputReader, matcher, null);
    }

    Result execute(String source, PropertyReader reader, Cancellation cancellation, List<ContextField> fields,
            ModuleReader moduleReader, InputReader inputReader, Matcher matcher, Runnable databaseFailure) {
        try (Arena arena = Arena.ofConfined(); Callback callback = new Callback(reader, databaseFailure);
                ModuleCallback moduleCallback = moduleReader == null ? null : new ModuleCallback(moduleReader, databaseFailure);
                InputCallback inputCallback = inputReader == null ? null : new InputCallback(inputReader)) {
            MemorySegment resultPointer = arena.allocate(ValueLayout.ADDRESS);
            int createStatus;
            try {
                createStatus = (int) create.invokeExact((long) MEMORY_LIMIT, WORK_BUDGET, resultPointer);
            } catch (Throwable e) {
                throw nativeFailure(e);
            }
            if (createStatus != OK) {
                return new Result(createStatus, "", "Unable to create Lua state.");
            }
            MemorySegment state = resultPointer.get(ValueLayout.ADDRESS, 0);
            try {
                if (!cancellation.register(state)) {
                    return new Result(CANCELLED, "", "Lua execution cancelled.");
                }
                try {
                    MemorySegment stub = linker.upcallStub(callback.handle(), READER, arena);
                    int readerStatus;
                    try {
                        readerStatus = (int) setReader.invokeExact(state, stub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (readerStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua property callback: " + readerStatus);
                    }
                    MemorySegment objectStub = linker.upcallStub(callback.objectHandle(), READER, arena);
                    int objectStatus;
                    try {
                        objectStatus = (int) setObjectReader.invokeExact(state, objectStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (objectStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua object callback: " + objectStatus);
                    }
                    MemorySegment environmentStub = linker.upcallStub(callback.environmentHandle(), READER, arena);
                    int environmentStatus;
                    try {
                        environmentStatus = (int) setEnvironmentReader.invokeExact(state, environmentStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (environmentStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua environment callback: " + environmentStatus);
                    }
                    MemorySegment writerStub = linker.upcallStub(callback.writerHandle(), WRITER, arena);
                    int writerStatus;
                    try {
                        writerStatus = (int) setWriter.invokeExact(state, writerStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (writerStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua property writer: " + writerStatus);
                    }
                    MemorySegment atomicStub = linker.upcallStub(callback.atomicHandle(), ATOMIC, arena);
                    int atomicStatus;
                    try {
                        atomicStatus = (int) setAtomic.invokeExact(state, atomicStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (atomicStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua atomic property callback: " + atomicStatus);
                    }
                    MemorySegment transferStub = linker.upcallStub(callback.transferHandle(), TRANSFER, arena);
                    int transferStatus;
                    try {
                        transferStatus = (int) setTransfer.invokeExact(state, transferStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (transferStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua property transfer callback: " + transferStatus);
                    }
                    MemorySegment directoryStub = linker.upcallStub(callback.directoryHandle(), DIRECTORY, arena);
                    int directoryStatus;
                    try {
                        directoryStatus = (int) setDirectory.invokeExact(state, directoryStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (directoryStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua property directory callback: " + directoryStatus);
                    }
                    MemorySegment pronounStub = linker.upcallStub(callback.pronounHandle(), READER, arena);
                    int pronounStatus;
                    try {
                        pronounStatus = (int) setPronoun.invokeExact(state, pronounStub, MemorySegment.NULL);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    if (pronounStatus != OK) {
                        throw new IllegalStateException("Unable to install Lua pronoun callback: " + pronounStatus);
                    }
                    if (moduleCallback != null) {
                        MemorySegment moduleStub = linker.upcallStub(moduleCallback.handle(), MODULE_READER, arena);
                        int moduleStatus;
                        try {
                            moduleStatus = (int) setModuleReader.invokeExact(state, moduleStub, MemorySegment.NULL);
                        } catch (Throwable e) {
                            throw nativeFailure(e);
                        }
                        if (matcher != null) {
                            MatchCallback matchCallback = new MatchCallback(matcher, databaseFailure);
                            MemorySegment stubMatch = linker.upcallStub(matchCallback.handle(), MATCHER, arena);
                            int matchStatus;
                            try {
                                matchStatus = (int) setMatcher.invokeExact(state, stubMatch, MemorySegment.NULL);
                            } catch (Throwable e) {
                                throw nativeFailure(e);
                            }
                            if (matchStatus != OK) {
                                throw new IllegalStateException("Unable to install Lua matcher: " + matchStatus);
                            }
                        }
                        if (moduleStatus != OK) {
                            throw new IllegalStateException("Unable to install Lua module callback: " + moduleStatus);
                        }
                    }
                    if (inputCallback != null) {
                        MemorySegment stubInput = linker.upcallStub(inputCallback.handle(), INPUT_READER, arena);
                        int inputStatus;
                        try {
                            inputStatus = (int) setInputReader.invokeExact(state, stubInput, MemorySegment.NULL);
                        } catch (Throwable e) {
                            throw nativeFailure(e);
                        }
                        if (inputStatus != OK) {
                            throw new IllegalStateException("Unable to install Lua input callback: " + inputStatus);
                        }
                    }
                    if (!fields.isEmpty()) {
                        MemorySegment entries = arena.allocate(CONTEXT_FIELD, fields.size());
                        for (int i = 0; i < fields.size(); i++) {
                            ContextField field = fields.get(i);
                            MemorySegment entry = entries.asSlice(i * CONTEXT_FIELD.byteSize(), CONTEXT_FIELD);
                            entry.set(ValueLayout.ADDRESS, CONTEXT_PATH, arena.allocateFrom(field.path()));
                            byte[] value = field.value() == null ? null : field.value().getBytes(StandardCharsets.UTF_8);
                            MemorySegment data = value == null ? MemorySegment.NULL : arena.allocate(Math.max(1, value.length), 1);
                            if (value != null) MemorySegment.copy(value, 0, data, ValueLayout.JAVA_BYTE, 0, value.length);
                            entry.set(ValueLayout.ADDRESS, CONTEXT_VALUE, data);
                            entry.set(ValueLayout.JAVA_LONG, CONTEXT_LENGTH, value == null ? 0 : value.length);
                            entry.set(ValueLayout.JAVA_INT, CONTEXT_TYPE, field.type().nativeValue);
                            entry.set(ValueLayout.JAVA_INT, CONTEXT_STATUS, field.status().nativeValue);
                        }
                        int contextStatus;
                        try {
                            contextStatus = (int) setContext.invokeExact(state, entries, (long) fields.size());
                        } catch (Throwable e) {
                            throw nativeFailure(e);
                        }
                        if (contextStatus != OK) {
                            throw new IllegalStateException("Unable to install Lua context: " + contextStatus);
                        }
                    }
                    byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
                    MemorySegment text = arena.allocate(Math.max(1, bytes.length), 1);
                    MemorySegment.copy(bytes, 0, text, ValueLayout.JAVA_BYTE, 0, bytes.length);
                    int status;
                    try {
                        status = (int) run.invokeExact(state, text, (long) bytes.length);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    return new Result(status, readBytes(arena, state, output, 16 * 1024),
                            readBytes(arena, state, message, 128 * 1024));
                } finally {
                    cancellation.unregister();
                }
            } finally {
                try {
                    close.invokeExact(state);
                } catch (Throwable e) {
                    throw nativeFailure(e);
                }
            }
        }
    }

    private static final class MatchCallback {
        private final Matcher matcher;
        private final Runnable databaseFailure;

        MatchCallback(Matcher matcher, Runnable databaseFailure) {
            this.matcher = matcher;
            this.databaseFailure = databaseFailure;
        }

        MethodHandle handle() {
            try {
                return MethodHandles.lookup().findVirtual(MatchCallback.class, "match",
                        MethodType.methodType(int.class, MemorySegment.class, int.class, MemorySegment.class,
                                long.class, MemorySegment.class, long.class, int.class, MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua match callback.", e);
            }

        }

        private int match(MemorySegment userdata, int library, MemorySegment name, long length,
                MemorySegment origin, long originLength, int typeMask, MemorySegment output) {
            try {
                UUID subject = origin.equals(MemorySegment.NULL) ? null
                        : UUID.fromString(Callback.decode(origin, originLength));
                Set<World.ObjectType> types = EnumSet.noneOf(World.ObjectType.class);
                int remaining = typeMask;
                for (World.ObjectType type : World.ObjectType.values()) {
                    if (typeMask == 0 || (typeMask & type.matchMask) != 0) types.add(type);
                    remaining &= ~type.matchMask;
                }
                if (remaining != 0) throw new IllegalArgumentException("Invalid Lua match type mask.");
                ObjectExamination.Target result = matcher.match(library != 0, Callback.decode(name, length), subject,
                        Set.copyOf(types));
                if (result.error() != null) {
                    if (result.error().equals("I don't see that here.")) return 1;
                    if (result.error().equals("I don't know which one you mean.")) return 2;
                    return 3;
                }
                byte[] uuid = result.id().toString().getBytes(StandardCharsets.US_ASCII);
                MemorySegment.copy(uuid, 0, output.reinterpret(uuid.length), ValueLayout.JAVA_BYTE, 0, uuid.length);
                return 0;
            } catch (ScriptPermissionException e) {
                return 4;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to match Lua object", e);
                reportDatabaseFailure(e, databaseFailure);
                return 3;
            }
        }
    }

    private static final class InputCallback implements AutoCloseable {
        private final InputReader reader;
        private Arena resultArena;

        InputCallback(InputReader reader) {
            this.reader = reader;
        }

        MethodHandle handle() {
            try {
                return MethodHandles.lookup().findVirtual(InputCallback.class, "read",
                        MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua input callback.", e);
            }
        }

        private int read(MemorySegment userdata, MemorySegment output, long length, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                if (length < 0 || length > 16 * 1024 || output.equals(MemorySegment.NULL)) {
                    throw new IllegalArgumentException("Invalid Lua output buffer.");
                }
                String value = reader.read(new String(output.reinterpret(length).toArray(ValueLayout.JAVA_BYTE),
                        StandardCharsets.UTF_8));
                if (value == null) return 1;
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > 4096) return 2;
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(MODULE.byteSize());
                fields.set(ValueLayout.ADDRESS, MODULE_SOURCE, Callback.copy(resultArena, bytes));
                fields.set(ValueLayout.JAVA_LONG, MODULE_LENGTH, bytes.length);
                return 0;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to read Lua interactive input", e);
                return 2;
            }
        }

        @Override
        public void close() {
            if (resultArena != null) resultArena.close();
        }
    }

    static List<ContextField> contextFields(ExecutionContext execution) {
        return contextFields(execution, true);
    }

    static List<ContextField> contextFields(ExecutionContext execution, boolean locationVisible) {
        List<ContextField> fields = new ArrayList<>();
        ExecutionContext.Command command = execution.command();
        add(fields, "origin.kind", command == null ? null : "command", ContextType.STRING,
                command == null ? ContextStatus.UNAVAILABLE : ContextStatus.AVAILABLE);
        add(fields, "origin.chain", null, ContextType.STRING, ContextStatus.UNAVAILABLE);
        add(fields, "invocation.kind", execution.exitInvocation() ? "exit" : null, ContextType.STRING,
                execution.exitInvocation() ? ContextStatus.AVAILABLE : ContextStatus.UNAVAILABLE);
        object(fields, "invocation.trigger", execution.process().trigger(),
                execution.process().trigger() == null ? ContextStatus.NOT_APPLICABLE : ContextStatus.AVAILABLE);
        object(fields, "invocation.caller", null,
                execution.exitInvocation() ? ContextStatus.NOT_APPLICABLE : ContextStatus.UNAVAILABLE);
        object(fields, "initiator", execution.process().invoker(), ContextStatus.AVAILABLE);
        object(fields, "location", locationVisible ? execution.process().location() : null,
                execution.process().location() == null ? ContextStatus.NOT_APPLICABLE
                        : locationVisible ? ContextStatus.AVAILABLE : ContextStatus.WITHHELD);
        object(fields, "script", execution.frame().revision().script(), ContextStatus.AVAILABLE);
        add(fields, "script.revisionId", execution.frame().revision().id().toString(),
                ContextType.STRING, ContextStatus.AVAILABLE);
        object(fields, "script.owner", execution.frame().revision().owner(), ContextStatus.AVAILABLE);
        object(fields, "authority.principal", execution.frame().principal(), ContextStatus.AVAILABLE);
        add(fields, "authority.mode", switch (execution.frame().authorityMode()) {
            case SCRIPT_OWNER -> "scriptOwner";
            case EXIT_OWNER -> "exitOwner";
            case INVOKER -> "invoker";
        }, ContextType.STRING, ContextStatus.AVAILABLE);
        add(fields, "process.id", execution.process().id().toString(), ContextType.STRING, ContextStatus.AVAILABLE);
        add(fields, "event", null, ContextType.STRING,
                execution.exitInvocation() ? ContextStatus.NOT_APPLICABLE : ContextStatus.UNAVAILABLE);
        boolean validLine = command != null && !command.input().truncated() && !command.input().rejected();
        add(fields, "command.line", validLine ? command.input().line() : null, ContextType.STRING,
                validLine ? ContextStatus.AVAILABLE : ContextStatus.UNAVAILABLE);
        add(fields, "command.name", command == null ? null : command.matchedName(), ContextType.STRING,
                command == null || command.matchedName() == null ? ContextStatus.UNAVAILABLE : ContextStatus.AVAILABLE);
        add(fields, "command.arguments", validLine ? command.arguments() : null, ContextType.STRING,
                validLine ? ContextStatus.AVAILABLE : ContextStatus.UNAVAILABLE);
        add(fields, "command.truncated", command == null ? null : command.input().truncated() ? "1" : "0",
                ContextType.BOOLEAN, command == null ? ContextStatus.UNAVAILABLE : ContextStatus.AVAILABLE);
        add(fields, "command.rejected", command == null ? null : command.input().rejected() ? "1" : "0",
                ContextType.BOOLEAN, command == null ? ContextStatus.UNAVAILABLE : ContextStatus.AVAILABLE);
        return List.copyOf(fields);
    }

    private static void object(List<ContextField> fields, String path, UUID id, ContextStatus status) {
        String value = id == null ? null : id.toString();
        add(fields, path + ".id", value, ContextType.STRING, status);
        add(fields, path + ".object", value, ContextType.HANDLE, status);
    }

    private static void add(List<ContextField> fields, String path, String value, ContextType type, ContextStatus status) {
        fields.add(new ContextField(path, value, type, status));
    }

    private static String readBytes(Arena arena, MemorySegment state, MethodHandle reader, int limit) {
        MemorySegment length = arena.allocate(ValueLayout.JAVA_LONG);
        try {
            MemorySegment pointer = (MemorySegment) reader.invokeExact(state, length);
            long size = length.get(ValueLayout.JAVA_LONG, 0);
            if (size < 0 || size > limit || pointer.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("Invalid Lua native result buffer.");
            }
            return new String(pointer.reinterpret(size).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            throw nativeFailure(e);
        }
    }

    private static RuntimeException nativeFailure(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException("Lua native call failed.", failure);
    }

    final class Cancellation {
        private boolean cancelled;
        private MemorySegment state;

        synchronized boolean register(MemorySegment value) {
            if (cancelled) return false;
            state = value;
            return true;
        }

        synchronized void unregister() {
            state = null;
        }

        synchronized void cancel() {
            cancelled = true;
            if (state != null) {
                try {
                    cancel.invokeExact(state);
                } catch (Throwable e) {
                    throw nativeFailure(e);
                }
            }
        }
    }

    private static final class Callback implements AutoCloseable {
        private final PropertyReader reader;
        private final Runnable databaseFailure;
        private Arena resultArena;

        Callback(PropertyReader reader, Runnable databaseFailure) {
            this.reader = reader;
            this.databaseFailure = databaseFailure;
        }

        MethodHandle objectHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "objectInformation",
                        MethodType.methodType(int.class, MemorySegment.class, int.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua object callback.", e);
            }
        }

        private int objectInformation(MemorySegment userdata, int operation, MemorySegment uuid, long uuidLength,
                MemorySegment reserved, long reservedLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                ObjectInformation.Operation[] operations = ObjectInformation.Operation.values();
                if (operation < 0 || operation >= operations.length || reservedLength != 0) {
                    throw new IllegalArgumentException("Invalid object information operation.");
                }
                Optional<DatabaseWorld.ScriptProperty> found = reader.objectInformation(
                        UUID.fromString(decode(uuid, uuidLength)), operations[operation]);
                if (found.isEmpty()) return PROPERTY_MISSING;
                byte[] type = found.get().type().name().getBytes(StandardCharsets.UTF_8);
                byte[] bytes = found.get().value().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > ObjectInformation.MAX_BYTES) return PROPERTY_LIMIT;
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(PROPERTY.byteSize());
                fields.set(ValueLayout.ADDRESS, TYPE_OFFSET, copy(resultArena, type));
                fields.set(ValueLayout.JAVA_LONG, TYPE_LENGTH_OFFSET, type.length);
                fields.set(ValueLayout.ADDRESS, VALUE_OFFSET, copy(resultArena, bytes));
                fields.set(ValueLayout.JAVA_LONG, VALUE_LENGTH_OFFSET, bytes.length);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (ObjectInformation.Limit e) {
                return PROPERTY_LIMIT;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_INVALID;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to read Lua object information", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        MethodHandle handle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "read",
                        MethodType.methodType(int.class, MemorySegment.class, int.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua property callback.", e);
            }
        }

        MethodHandle writerHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "write",
                        MethodType.methodType(int.class, MemorySegment.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua property writer callback.", e);
            }
        }

        MethodHandle environmentHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "readEnvironment",
                        MethodType.methodType(int.class, MemorySegment.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua environment callback.", e);
            }
        }

        MethodHandle directoryHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "directory",
                        MethodType.methodType(int.class, MemorySegment.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua property directory callback.", e);
            }
        }

        MethodHandle atomicHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "atomic",
                        MethodType.methodType(int.class, MemorySegment.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua atomic property callback.", e);
            }
        }

        MethodHandle pronounHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "pronoun",
                        MethodType.methodType(int.class, MemorySegment.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua pronoun callback.", e);
            }
        }

        private int pronoun(MemorySegment userdata, int substitution, MemorySegment uuid, long uuidLength,
                MemorySegment input, long inputLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                if (substitution != 0 && substitution != 1) {
                    throw new IllegalArgumentException("Invalid pronoun operation.");
                }
                String resolved = reader.pronoun(UUID.fromString(decode(uuid, uuidLength)),
                        substitution != 0, decode(input, inputLength));
                byte[] bytes = resolved.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > PronounService.MAX_BYTES) return PROPERTY_LIMIT;
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(MODULE.byteSize());
                fields.set(ValueLayout.ADDRESS, MODULE_SOURCE, copy(resultArena, bytes));
                fields.set(ValueLayout.JAVA_LONG, MODULE_LENGTH, bytes.length);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (PronounService.Limit e) {
                return PROPERTY_LIMIT;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_INVALID;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to resolve Lua pronouns", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        MethodHandle transferHandle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "transfer",
                        MethodType.methodType(int.class, MemorySegment.class, int.class, int.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua property transfer callback.", e);
            }
        }

        private int transfer(MemorySegment userdata, int move, int pattern,
                MemorySegment source, long sourceLength, MemorySegment destination, long destinationLength,
                MemorySegment sourcePath, long sourcePathLength, MemorySegment destinationPath, long destinationPathLength,
                MemorySegment result) {
            try {
                if ((move != 0 && move != 1) || (pattern != 0 && pattern != 1)) {
                    throw new IllegalArgumentException("Invalid property transfer operation.");
                }
                int count = reader.transfer(UUID.fromString(decode(source, sourceLength)),
                        UUID.fromString(decode(destination, destinationLength)), decode(sourcePath, sourcePathLength),
                        decode(destinationPath, destinationPathLength), pattern != 0, move != 0);
                result.reinterpret(ValueLayout.JAVA_LONG.byteSize()).set(ValueLayout.JAVA_LONG, 0, count);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (PropertyTransfers.Missing e) {
                return PROPERTY_MISSING;
            } catch (PropertyTransfers.Conflict e) {
                return PROPERTY_CONFLICT;
            } catch (PropertyTree.LimitException e) {
                return PROPERTY_LIMIT;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_INVALID;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to transfer Lua script properties", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private int atomic(MemorySegment userdata, int operation, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment type, long typeLength,
                MemorySegment value, long valueLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                DatabaseWorld.AtomicPropertyOperation action = switch (operation) {
                    case 0 -> DatabaseWorld.AtomicPropertyOperation.INCREMENT;
                    case 1 -> DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND;
                    default -> throw new IllegalArgumentException("Invalid atomic property operation.");
                };
                DatabaseWorld.ScriptProperty updated = reader.update(UUID.fromString(decode(uuid, uuidLength)),
                        decode(path, pathLength), action, PropertyCommand.Type.valueOf(decode(type, typeLength)),
                        decodeValue(value, valueLength));
                byte[] resultType = updated.type().name().getBytes(StandardCharsets.UTF_8);
                byte[] resultValue = updated.value().getBytes(StandardCharsets.UTF_8);
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(PROPERTY.byteSize());
                fields.set(ValueLayout.ADDRESS, TYPE_OFFSET, copy(resultArena, resultType));
                fields.set(ValueLayout.JAVA_LONG, TYPE_LENGTH_OFFSET, resultType.length);
                fields.set(ValueLayout.ADDRESS, VALUE_OFFSET, copy(resultArena, resultValue));
                fields.set(ValueLayout.JAVA_LONG, VALUE_LENGTH_OFFSET, resultValue.length);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (DatabaseWorld.PropertySizeException e) {
                return PROPERTY_LIMIT;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_INVALID;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to update Lua script property", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private int directory(MemorySegment userdata, int operation, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment pattern, long patternLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                PropertyDirectories.Operation query = switch (operation) {
                    case 0 -> PropertyDirectories.Operation.IS_DIR;
                    case 1 -> PropertyDirectories.Operation.FIND;
                    case 2 -> PropertyDirectories.Operation.LIST_DIR;
                    default -> throw new IllegalArgumentException("Invalid directory operation.");
                };
                PropertyDirectories.Result value = reader.directory(UUID.fromString(decode(uuid, uuidLength)),
                        query, decode(path, pathLength), decode(pattern, patternLength));
                if (query == PropertyDirectories.Operation.IS_DIR) {
                    return value.directory() ? PROPERTY_FOUND : PROPERTY_MISSING;
                }
                List<byte[]> paths = new ArrayList<>();
                int size = 0;
                int pathBytes = 0;
                for (String entry : value.paths()) {
                    byte[] bytes = entry.getBytes(StandardCharsets.UTF_8);
                    pathBytes += bytes.length;
                    if (paths.size() >= PropertyDirectories.MAX_VALUES ||
                            pathBytes > PropertyDirectories.MAX_PATH_BYTES) {
                        throw new PropertyTree.LimitException();
                    }
                    size += 4 + bytes.length;
                    paths.add(bytes);
                }
                ByteBuffer buffer = ByteBuffer.allocate(size);
                for (byte[] bytes : paths) buffer.putInt(bytes.length).put(bytes);
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(MODULE.byteSize());
                fields.set(ValueLayout.ADDRESS, MODULE_SOURCE, copy(resultArena, buffer.array()));
                fields.set(ValueLayout.JAVA_LONG, MODULE_LENGTH, size);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (PropertyTree.LimitException e) {
                return PROPERTY_LIMIT;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_INVALID;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to query Lua script properties", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private int write(MemorySegment userdata, int operation, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment type, long typeLength,
                MemorySegment value, long valueLength) {
            try {
                UUID target = UUID.fromString(decode(uuid, uuidLength));
                String propertyPath = decode(path, pathLength);
                if (operation == 0) return reader.canWrite(target, propertyPath) ? PROPERTY_FOUND : PROPERTY_DENIED;
                PropertyCommand.Operation action = switch (operation) {
                    case 1 -> PropertyCommand.Operation.SET;
                    case 2 -> PropertyCommand.Operation.DELETE_VALUE;
                    case 3 -> PropertyCommand.Operation.DELETE;
                    default -> throw new IllegalArgumentException("Invalid property operation.");
                };
                PropertyCommand.Type propertyType = operation == 1
                        ? PropertyCommand.Type.valueOf(decode(type, typeLength)) : null;
                String propertyValue = operation == 1 ? decodeValue(value, valueLength) : "";
                reader.mutate(target, propertyPath, action, propertyType, propertyValue);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_MISSING;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to write Lua script property", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private int read(MemorySegment userdata, int metadataOnly, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                String target = decode(uuid, uuidLength);
                String propertyPath = decode(path, pathLength);
                UUID id = UUID.fromString(target);
                Optional<DatabaseWorld.ScriptProperty> property = metadataOnly != 0
                        ? reader.inspect(id, propertyPath) : reader.read(id, propertyPath);
                if (property.isEmpty()) return PROPERTY_MISSING;
                String value = property.get().value();
                if (value.length() > MEMORY_LIMIT) return PROPERTY_FAILED;
                byte[] type = property.get().type().name().getBytes(StandardCharsets.UTF_8);
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MEMORY_LIMIT) return PROPERTY_FAILED;
                resultArena = Arena.ofConfined();
                MemorySegment typeData = copy(resultArena, type);
                MemorySegment valueData = copy(resultArena, bytes);
                MemorySegment fields = result.reinterpret(PROPERTY.byteSize());
                fields.set(ValueLayout.ADDRESS, TYPE_OFFSET, typeData);
                fields.set(ValueLayout.JAVA_LONG, TYPE_LENGTH_OFFSET, type.length);
                fields.set(ValueLayout.ADDRESS, VALUE_OFFSET, valueData);
                fields.set(ValueLayout.JAVA_LONG, VALUE_LENGTH_OFFSET, bytes.length);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_FAILED;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to read Lua script property", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private int readEnvironment(MemorySegment userdata, int reserved, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                Optional<DatabaseWorld.EnvironmentProperty> found = reader.readEnvironment(
                        UUID.fromString(decode(uuid, uuidLength)), decode(path, pathLength));
                if (found.isEmpty()) return PROPERTY_MISSING;
                DatabaseWorld.EnvironmentProperty entry = found.get();
                String value = entry.property().value();
                if (value.length() > MEMORY_LIMIT) return PROPERTY_FAILED;
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MEMORY_LIMIT) return PROPERTY_FAILED;
                byte[] type = entry.property().type().name().getBytes(StandardCharsets.UTF_8);
                byte[] source = entry.source().toString().getBytes(StandardCharsets.UTF_8);
                resultArena = Arena.ofConfined();
                MemorySegment fields = result.reinterpret(ENVIRONMENT_PROPERTY.byteSize());
                fields.set(ValueLayout.ADDRESS, TYPE_OFFSET, copy(resultArena, type));
                fields.set(ValueLayout.JAVA_LONG, TYPE_LENGTH_OFFSET, type.length);
                fields.set(ValueLayout.ADDRESS, VALUE_OFFSET, copy(resultArena, bytes));
                fields.set(ValueLayout.JAVA_LONG, VALUE_LENGTH_OFFSET, bytes.length);
                fields.set(ValueLayout.ADDRESS, ENVIRONMENT_SOURCE, copy(resultArena, source));
                fields.set(ValueLayout.JAVA_LONG, ENVIRONMENT_SOURCE_LENGTH, source.length);
                return PROPERTY_FOUND;
            } catch (ScriptPermissionException e) {
                return PROPERTY_DENIED;
            } catch (IllegalArgumentException | CharacterCodingException e) {
                return PROPERTY_FAILED;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to read Lua environment property", e);
                reportDatabaseFailure(e, databaseFailure);
                return PROPERTY_FAILED;
            }
        }

        private static String decode(MemorySegment pointer, long length) throws CharacterCodingException {
            return decode(pointer, length, 64 * 1024);
        }

        private static String decodeValue(MemorySegment pointer, long length) throws CharacterCodingException {
            return decode(pointer, length, MEMORY_LIMIT);
        }

        private static String decode(MemorySegment pointer, long length, int limit) throws CharacterCodingException {
            if (length < 0 || length > limit || pointer.equals(MemorySegment.NULL)) {
                throw new IllegalArgumentException("Invalid Lua callback argument.");
            }
            byte[] bytes = pointer.reinterpret(length).toArray(ValueLayout.JAVA_BYTE);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        }

        private static MemorySegment copy(Arena arena, byte[] bytes) {
            MemorySegment result = arena.allocate(Math.max(1, bytes.length), 1);
            MemorySegment.copy(bytes, 0, result, ValueLayout.JAVA_BYTE, 0, bytes.length);
            return result;
        }

        @Override
        public void close() {
            if (resultArena != null) resultArena.close();
        }
    }

    private static final class ModuleCallback implements AutoCloseable {
        private final ModuleReader reader;
        private final Runnable databaseFailure;
        private Arena resultArena;

        ModuleCallback(ModuleReader reader, Runnable databaseFailure) {
            this.reader = reader;
            this.databaseFailure = databaseFailure;
        }

        MethodHandle handle() {
            try {
                return MethodHandles.lookup().findVirtual(ModuleCallback.class, "read",
                        MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, long.class,
                                MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua module callback.", e);
            }
        }

        private int read(MemorySegment userdata, MemorySegment uuid, long uuidLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                String id = Callback.decode(uuid, uuidLength);
                Optional<String> source = reader.read(UUID.fromString(id));
                if (source.isEmpty()) return MODULE_UNAVAILABLE;
                if (source.get().length() > ScriptText.MAX_BYTES) return MODULE_FAILED;
                byte[] bytes = source.get().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > ScriptText.MAX_BYTES) return MODULE_FAILED;
                resultArena = Arena.ofConfined();
                MemorySegment data = Callback.copy(resultArena, bytes);
                MemorySegment fields = result.reinterpret(MODULE.byteSize());
                fields.set(ValueLayout.ADDRESS, MODULE_SOURCE, data);
                fields.set(ValueLayout.JAVA_LONG, MODULE_LENGTH, bytes.length);
                return MODULE_FOUND;
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Unable to load Lua library", e);
                reportDatabaseFailure(e, databaseFailure);
                return MODULE_FAILED;
            }

        }

        @Override
        public void close() {
            if (resultArena != null) resultArena.close();
        }

    }

    private static void reportDatabaseFailure(Throwable error, Runnable databaseFailure) {
        if (error instanceof SQLException && databaseFailure != null) databaseFailure.run();
    }
}
