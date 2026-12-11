package org.tinymire.mpi;

/**
 * Who code runs for and with whose authority.
 *
 * @param player the player who caused the code to run ({@code me})
 * @param trigger the object the code runs on ({@code this})
 * @param perms the object whose authority the permission policy judges the code by
 */
record Context(int player, int trigger, int perms) {
}
