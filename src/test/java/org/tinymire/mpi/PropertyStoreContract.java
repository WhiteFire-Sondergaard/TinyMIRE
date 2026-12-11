package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

/** Behavioral contract for a legacy-compatible text property adapter. */
public abstract class PropertyStoreContract {
    protected static final int HOLDER = 10;
    private static final int OTHER_HOLDER = 11;

    private PropertyStore store;

    protected abstract PropertyStore newStore();

    @Before
    public void createStore() {
        store = newStore();
    }

    @Test
    public void unsetPropertiesReadAsEmpty() {
        assertEquals("", store.get(HOLDER, "_nothing/here"));
    }

    @Test
    public void storedValuesReadBack() {
        store.set(HOLDER, "_gift/left", "001 002 ");
        assertEquals("001 002 ", store.get(HOLDER, "_gift/left"));
    }

    @Test
    public void namesIgnoreCaseAndLeadingSlashes() {
        store.set(HOLDER, "_Mixed/Case", "x");
        assertEquals("x", store.get(HOLDER, "//_mixed/CASE"));
    }

    @Test
    public void writingDifferentCaseReplacesValue() {
        store.set(HOLDER, "_greeting", "hello");
        store.set(HOLDER, "_GREETING", "hi");
        assertEquals("hi", store.get(HOLDER, "_greeting"));
    }

    @Test
    public void storingEmptyClearsTheValue() {
        store.set(HOLDER, "_t", "x");
        store.set(HOLDER, "/_T", "");
        assertEquals("", store.get(HOLDER, "_t"));
    }

    @Test
    public void removingAnUnsetPropertyIsHarmless() {
        store.set(OTHER_HOLDER, "_t", "");
        assertEquals("", store.get(OTHER_HOLDER, "_t"));
    }

    @Test
    public void objectsHaveSeparateProperties() {
        store.set(HOLDER, "_t", "mine");
        assertEquals("", store.get(OTHER_HOLDER, "_t"));
    }
}
