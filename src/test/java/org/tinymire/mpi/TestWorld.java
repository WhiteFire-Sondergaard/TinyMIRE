package org.tinymire.mpi;

import java.time.Clock;
import java.util.Random;
import org.tinymire.mpi.emulated.EmulatedWorld;
import org.tinymire.mpi.emulated.InMemoryObjects;
import org.tinymire.mpi.emulated.InMemoryProperties;

/** A small town square, and an engine that runs MPI on the builder's box in it. */
final class TestWorld {
    static final int ROOM = 0;
    static final int WIZARD = 1;
    static final int BUILDER = 2;
    static final int VISITOR = 3;
    static final int BOX = 10;
    private static final long SEED = 1234;

    final InMemoryObjects objects = new InMemoryObjects()
            .add(ROOM, "Town Square", ObjectType.ROOM, WIZARD, Dbref.NOTHING)
            .add(WIZARD, "Wizard", ObjectType.PLAYER, WIZARD, ROOM)
            .add(BUILDER, "Builder", ObjectType.PLAYER, BUILDER, ROOM)
            .add(VISITOR, "Visitor", ObjectType.PLAYER, VISITOR, ROOM)
            .add(BOX, "gift box", ObjectType.THING, BUILDER, ROOM)
            .makeWizard(WIZARD);
    final InMemoryProperties properties = new InMemoryProperties();
    final MpiEngine engine;

    TestWorld() {
        this(MpiEngine.DEFAULT_MAX_COMMANDS);
    }

    TestWorld(int maxCommands) {
        this(maxCommands, Clock.systemUTC());
    }

    TestWorld(Clock clock) {
        this(MpiEngine.DEFAULT_MAX_COMMANDS, clock);
    }

    private TestWorld(int maxCommands, Clock clock) {
        engine = new MpiEngine(EmulatedWorld.of(objects, properties), new Random(SEED), clock, maxCommands);
    }

    /** Runs MPI as the builder on the box. */
    RunResult run(String source) {
        return run(source, BUILDER);
    }

    RunResult run(String source, int player) {
        return engine.run(MpiRequest.of(source, player, BOX));
    }

    String output(String source) {
        return run(source).output();
    }

    String output(String source, int player) {
        return run(source, player).output();
    }

    String boxProp(String name) {
        return properties.get(BOX, name);
    }
}
