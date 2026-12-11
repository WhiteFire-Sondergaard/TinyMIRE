package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.tinymire.mpi.GiftBox.concat;
import static org.tinymire.mpi.GiftBox.giftNames;
import static org.tinymire.mpi.GiftBox.sorted;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.Test;

/** Checks a stateful legacy workflow over two full gift-pile cycles. */
public class GiftPickerLongRunTest {
    private static final List<String> STARTING = giftNames(100);
    private static final List<String> ADDED =
            IntStream.rangeClosed(1, 20).mapToObj(n -> "added gift " + n).toList();
    private static final int PICKS_BETWEEN_ADDS = 6;

    private final GiftBox box = new GiftBox();

    @Test
    public void picks120ShowAll120GiftsOnce() {
        assertEquals(sorted(concat(STARTING, ADDED)), sorted(session(120)));
    }

    @Test
    public void picks240ShowAll120GiftsTwiceInANewOrder() {
        List<String> picked = session(240);
        List<String> firstCycle = picked.subList(0, 120);
        List<String> secondCycle = picked.subList(120, 240);
        List<String> everything = sorted(concat(STARTING, ADDED));
        assertEquals(everything, sorted(firstCycle));
        assertEquals(everything, sorted(secondCycle));
        assertNotEquals(firstCycle, secondCycle);
    }

    private List<String> session(int pickCount) {
        box.add(STARTING);
        Iterator<String> toAdd = ADDED.iterator();
        List<String> picked = new ArrayList<>();
        for (int pickNumber = 0; pickNumber < pickCount; pickNumber++) {
            if (pickNumber % PICKS_BETWEEN_ADDS == 0 && toAdd.hasNext()) {
                box.add(List.of(toAdd.next()));
            }
            picked.add(box.pick());
        }
        return picked;
    }
}
