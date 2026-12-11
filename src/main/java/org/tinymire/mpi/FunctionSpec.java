package org.tinymire.mpi;

/**
 * A built-in function and the evaluation flags legacy/include/mfunlist.h gives it.
 *
 * @param preparse evaluate the arguments before the call
 * @param postparse evaluate the result after the call
 * @param strip strip spaces from the raw argument text first
 * @param maxArgs most arguments; negative means every comma stays in one argument
 */
record FunctionSpec(String name, MpiFunction body, boolean preparse, boolean postparse,
                    boolean strip, int minArgs, int maxArgs) {
}
