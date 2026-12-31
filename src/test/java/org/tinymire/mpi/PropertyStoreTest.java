package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.Test;

/** The rules PropertyStore applies before a subclass sees a call. */
public class PropertyStoreTest {
    private static final class RecordingStore extends PropertyStore {
        final List<String> calls = new ArrayList<>();

        @Override
        protected Optional<String> read(int dbref, String path) {
            calls.add("read #" + dbref + " " + path);
            return Optional.empty();
        }

        @Override
        protected void write(int dbref, String path, String value) {
            calls.add("write #" + dbref + " " + path + "=" + value);
        }

        @Override
        protected void remove(int dbref, String path) {
            calls.add("remove #" + dbref + " " + path);
        }
    }

    @Test
    public void emptyValueRemovesThePropertyAndUnsetsReadAsEmpty() {
        RecordingStore store = new RecordingStore();
        store.set(10, "/_t", "");
        assertEquals("", store.get(10, "_t"));
        assertEquals(List.of("remove #10 _t", "read #10 _t"), store.calls);
    }

    @Test
    public void subclassReceivesNormalizedPaths() {
        RecordingStore store = new RecordingStore();
        store.set(10, "//_gift//left/", "001 ");
        store.get(10, "/_gift///left/");
        assertEquals(List.of("write #10 _gift/left=001 ", "read #10 _gift/left"), store.calls);
    }
}
