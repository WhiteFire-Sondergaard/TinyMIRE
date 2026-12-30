package org.tinymire.mpi;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

/**
 * Runs MPI against a world.
 *
 * <p>The engine holds only configuration; each {@link #run} gets its own variables,
 * functions and counters, so runs don't share state. The world and the random generator
 * are shared: runs on several threads need a world and a generator that allow it.
 */
public final class MpiEngine {
    /** The legacy default for @tune mpi_max_commands. */
    public static final int DEFAULT_MAX_COMMANDS = 2048;

    private final Optional<MpiWorld> world;
    private final RandomGenerator random;
    private final Clock clock;
    private final int maxCommands;
    private final Map<String, FunctionSpec> functions = FunctionTable.build();

    /**
     * @param random the source for {dice}, {rand} and {lrand}
     * @param clock the source for {secs}, {time} and {date}; its zone is the server's local time
     * @param maxCommands how many function calls one run may make
     */
    public MpiEngine(MpiWorld world, RandomGenerator random, Clock clock, int maxCommands) {
        if (maxCommands < 1) {
            throw new IllegalArgumentException("maxCommands must be at least 1, was " + maxCommands);
        }
        this.world = Optional.of(Objects.requireNonNull(world, "world"));
        this.random = Objects.requireNonNull(random, "random");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxCommands = maxCommands;
    }

    public MpiEngine(MpiWorld world, RandomGenerator random) {
        this(world, random, Clock.systemDefaultZone(), DEFAULT_MAX_COMMANDS);
    }

    private MpiEngine() {
        this.world = Optional.empty();
        this.random = ThreadLocalRandom.current();
        this.clock = Clock.systemDefaultZone();
        this.maxCommands = DEFAULT_MAX_COMMANDS;
    }

    static MpiEngine descriptionEngine() {
        return new MpiEngine();
    }

    public RunResult run(MpiRequest request) {
        return new Invocation(this, request).run(request);
    }

    public int maxCommands() {
        return maxCommands;
    }

    MpiWorld world() {
        return world.orElseThrow(() -> new IllegalStateException("World access is unavailable in descriptions."));
    }

    RandomGenerator random() {
        return random;
    }

    Clock clock() {
        return clock;
    }

    Map<String, FunctionSpec> functions() {
        return functions;
    }
}
