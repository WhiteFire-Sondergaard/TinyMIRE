package org.tinymire.mpi;

import java.util.List;

/** A built-in function's body. It may throw what {@link Invocation#abort} returns. */
@FunctionalInterface
interface MpiFunction {
    String call(Invocation mpi, Context ctx, List<String> args);
}
