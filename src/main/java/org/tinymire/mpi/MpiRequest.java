package org.tinymire.mpi;

/**
 * One piece of MPI to run, with the variables the server supplies.
 *
 * @param source the MPI text
 * @param player the player who caused the code to run ({@code me})
 * @param trigger the object it runs on ({@code this}); its owner's permissions apply
 * @param arg the {@code {&arg}} variable, such as a command's argument
 * @param how the {@code {&how}} variable, which also prefixes error messages
 * @param cmd the {@code {&cmd}} variable, the command that was typed
 */
public record MpiRequest(String source, int player, int trigger, String arg, String how,
                         String cmd) {
    /** The {@code how} the legacy server uses for {@code @mpi}. */
    public static final String DEFAULT_HOW = "(MPI)";

    public static MpiRequest of(String source, int player, int trigger) {
        return new MpiRequest(source, player, trigger, "", DEFAULT_HOW, "");
    }

    public MpiRequest withArg(String newArg) {
        return new MpiRequest(source, player, trigger, newArg, how, cmd);
    }

    public MpiRequest withHow(String newHow) {
        return new MpiRequest(source, player, trigger, arg, newHow, cmd);
    }

    public MpiRequest withCmd(String newCmd) {
        return new MpiRequest(source, player, trigger, arg, how, newCmd);
    }
}
