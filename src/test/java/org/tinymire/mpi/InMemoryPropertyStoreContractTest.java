package org.tinymire.mpi;

import org.tinymire.mpi.emulated.InMemoryProperties;

public class InMemoryPropertyStoreContractTest extends PropertyStoreContract {
    @Override
    protected PropertyStore newStore() {
        return new InMemoryProperties();
    }
}
