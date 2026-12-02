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
import java.util.Optional;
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
    private static final FunctionDescriptor READER = FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);

    @FunctionalInterface
    interface PropertyReader {
        Optional<ExperimentalWorld.ScriptProperty> read(UUID target, String path) throws SQLException;
    }

    record Result(int status, String output, String message) { }

    private final Linker linker;
    private final MethodHandle create;
    private final MethodHandle setReader;
    private final MethodHandle run;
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
            setReader = downcall(library, "tinymire_lua_set_property_reader", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            run = downcall(library, "tinymire_lua_run", FunctionDescriptor.of(ValueLayout.JAVA_INT,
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

    Result execute(String source, PropertyReader reader, Cancellation cancellation) {
        try (Arena arena = Arena.ofConfined(); Callback callback = new Callback(reader)) {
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
                    byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
                    MemorySegment text = arena.allocate(Math.max(1, bytes.length), 1);
                    MemorySegment.copy(bytes, 0, text, ValueLayout.JAVA_BYTE, 0, bytes.length);
                    int status;
                    try {
                        status = (int) run.invokeExact(state, text, (long) bytes.length);
                    } catch (Throwable e) {
                        throw nativeFailure(e);
                    }
                    return new Result(status, readBytes(arena, state, output), readBytes(arena, state, message));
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

    private static String readBytes(Arena arena, MemorySegment state, MethodHandle reader) {
        MemorySegment length = arena.allocate(ValueLayout.JAVA_LONG);
        try {
            MemorySegment pointer = (MemorySegment) reader.invokeExact(state, length);
            long size = length.get(ValueLayout.JAVA_LONG, 0);
            if (size < 0 || size > 16 * 1024 || pointer.equals(MemorySegment.NULL)) {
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
        private Arena resultArena;

        Callback(PropertyReader reader) {
            this.reader = reader;
        }

        MethodHandle handle() {
            try {
                return MethodHandles.lookup().findVirtual(Callback.class, "read",
                        MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, long.class,
                                MemorySegment.class, long.class, MemorySegment.class)).bindTo(this);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new IllegalStateException("Unable to create Lua property callback.", e);
            }
        }

        private int read(MemorySegment userdata, MemorySegment uuid, long uuidLength,
                MemorySegment path, long pathLength, MemorySegment result) {
            try {
                if (resultArena != null) {
                    resultArena.close();
                    resultArena = null;
                }
                String target = decode(uuid, uuidLength);
                String propertyPath = decode(path, pathLength);
                Optional<ExperimentalWorld.ScriptProperty> property = reader.read(UUID.fromString(target), propertyPath);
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
                return PROPERTY_FAILED;
            }
        }

        private static String decode(MemorySegment pointer, long length) throws CharacterCodingException {
            if (length < 0 || length > 64 * 1024 || pointer.equals(MemorySegment.NULL)) {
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
}
