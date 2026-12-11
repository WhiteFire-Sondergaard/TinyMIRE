package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.tinymire.mpi.GiftBox.concat;
import static org.tinymire.mpi.GiftBox.giftNames;
import static org.tinymire.mpi.GiftBox.sorted;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;
import static org.tinymire.mpi.TestWorld.VISITOR;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.Test;

/** The legacy gift-picker workflow, run end to end. */
public class GiftPickerTest {
    private final GiftBox box = new GiftBox();

    @Test
    public void rebuildBuildsAll999Codes() {
        String codes = box.town.boxProp("_gift/all");
        assertEquals(3996, codes.length());
        assertTrue(codes.startsWith("001 002 ") && codes.endsWith("998 999 "));
    }

    @Test
    public void rebuildWipesADamagedCodeList() {
        String good = box.town.boxProp("_gift/all");
        box.town.properties.set(BOX, "_gift/all", "001 002 0");
        box.command("rebuild", BUILDER, "");
        assertEquals(good, box.town.boxProp("_gift/all"));
    }

    @Test
    public void onlyGiftAdminsCanRebuild() {
        assertEquals("Only gift admins can rebuild the code list.", box.command("rebuild", VISITOR, "").output());
    }

    @Test
    public void emptyPile() {
        assertEquals("The gift pile is empty!", box.pick());
    }

    @Test
    public void everyGiftOncePerCycle() {
        List<String> gifts = giftNames(37);
        box.add(gifts);
        List<List<String>> cycles = List.of(box.picks(37), box.picks(37), box.picks(37));
        for (List<String> cycle : cycles) {
            assertEquals(sorted(gifts), sorted(cycle));
        }
        assertNotEquals(cycles.get(0), cycles.get(1));
    }

    @Test
    public void giftAddedMidCycleJoinsTheCurrentCycle() {
        box.add(giftNames(5));
        List<String> firstPart = box.picks(2);
        box.add(List.of("late gift"));
        List<String> rest = box.picks(4);
        assertEquals(sorted(concat(giftNames(5), List.of("late gift"))), sorted(concat(firstPart, rest)));
        assertEquals("", box.left());
    }

    @Test
    public void refusesTheThousandthGift() {
        box.town.properties.set(BOX, "_gift/list#", "999");
        assertEquals("The gift pile is full (999 gifts).",
                box.command("addgift", VISITOR, "one too many").output());
    }

    @Test
    public void listShowsFiftyNumberedGiftsPerPage() {
        box.add(giftNames(120));
        RunResult result = box.command("listgifts", BUILDER, "3");
        List<String> expected = IntStream.rangeClosed(101, 120).mapToObj(n -> n + ". gift " + n).toList();
        assertEquals(expected, result.linesFor(BUILDER));
        assertEquals("Page 3 of 3 (120 gifts).", result.output());
    }

    @Test
    public void preservesCommasAndNestedExpressionsInGiftText() {
        box.add(List.of("socks, red {with:x,1,{&x}}"));
        assertEquals("socks, red {with:x,1,{&x}}", box.pick());
    }
}
