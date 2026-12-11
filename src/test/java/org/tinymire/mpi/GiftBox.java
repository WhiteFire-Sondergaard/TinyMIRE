package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;
import static org.tinymire.mpi.TestWorld.VISITOR;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/** The gift-picker commands bound to an in-memory world fixture. */
final class GiftBox {
    static final String ADMINS = "Elf Builder Reindeer";
    private static final String PICK_PREFIX = "You pick a gift: ";

    final TestWorld town = new TestWorld();

    GiftBox() {
        town.properties.set(BOX, "_gift/admins", ADMINS);
        assertEquals("Codes 001-999 are built.", command("rebuild", BUILDER, "").output());
    }

    RunResult command(String name, int player, String arg) {
        return town.engine.run(MpiRequest.of(script(name), player, BOX).withArg(arg));
    }

    void add(List<String> gifts) {
        for (String gift : gifts) {
            String output = command("addgift", VISITOR, gift).output();
            assertTrue(output, output.startsWith("Gift #"));
        }
    }

    /** The gift picked, or the command's whole output if it didn't pick one. */
    String pick() {
        String output = command("pickgift", VISITOR, "").output();
        return output.startsWith(PICK_PREFIX) ? output.substring(PICK_PREFIX.length()) : output;
    }

    List<String> picks(int count) {
        List<String> picked = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            picked.add(pick());
        }
        return picked;
    }

    String left() {
        return town.boxProp("_gift/left");
    }

    static List<String> giftNames(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> "gift " + n).toList();
    }

    static List<String> sorted(List<String> items) {
        return items.stream().sorted().toList();
    }

    static List<String> concat(List<String> first, List<String> second) {
        List<String> both = new ArrayList<>(first);
        both.addAll(second);
        return both;
    }

    private static String script(String name) {
        try (InputStream in = GiftBox.class.getResourceAsStream("/gift/" + name + ".mpi")) {
            if (in == null) {
                throw new IllegalArgumentException("No gift script " + name);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return text.replace("\r", "").replace("\n", "").replace("#BOX", Dbref.format(BOX));
        } catch (IOException e) {
            throw new UncheckedIOException("Reading gift script " + name, e);
        }
    }
}
