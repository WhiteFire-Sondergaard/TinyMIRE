package org.tinymire;

import java.io.IOException;
import java.sql.SQLException;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface World {
    record Look(String name, ObjectType type, String description, List<String> contents, boolean detail) {
        Look(String name, ObjectType type, String description, List<String> contents) {
            this(name, type, description, contents, false);
        }
    }
    record RoomAudience(UUID room, String speaker, List<UUID> recipients) { }
    record HomeMove(RoomAudience departure, RoomAudience arrival) { }
    enum ScriptLanguage { JS, LUA, MUF, MPI }
    // Match mask values are shared with native/lua/shim.h.
    enum ObjectType {
        ROOM(1), PERSONA(2), EXIT(4), THING(8), SCRIPT(16), GROUP(32);

        final int matchMask;

        ObjectType(int matchMask) {
            this.matchMask = matchMask;
        }
    }
    record ScriptDraft(UUID id, String name, ScriptLanguage language, String source) { }
    record CommandInput(String line, boolean truncated, boolean rejected) { }
    record LookCommand(CommandInput input, String name, String arguments) { }
    record ScriptInput(String text, boolean truncated, boolean rejected) { }
    interface ScriptInteraction {
        void output(String text) throws IOException;
        ScriptInput readLine() throws IOException;
        void cancel();
        default void databaseFailure() { }
    }
    enum MoveResult {
        MOVED, NOT_FOUND, AMBIGUOUS, UNAVAILABLE, DENIED, AUTHORITY_UNAVAILABLE,
        SCRIPT, SCRIPT_ABORTED, SCRIPT_FAILED, SCRIPT_LIMIT, SCRIPT_BUSY, SCRIPT_TIMEOUT
    }
    record MoveOutcome(MoveResult result, String standard, String error) {
        MoveOutcome(MoveResult result) {
            this(result, "", "");
        }
    }

    boolean isAddressBlocked(InetAddress address) throws SQLException;
    Optional<UUID> authenticate(String name, String password, InetAddress address) throws SQLException;
    boolean isWizard(UUID persona) throws SQLException;
    Look look(UUID actor, String target) throws SQLException;
    default Look look(UUID actor, String target, LookCommand command) throws SQLException {
        return look(actor, target);
    }
    default Look look(UUID actor) throws SQLException {
        return look(actor, "");
    }
    HomeMove goHome(UUID actor) throws SQLException;
    MoveOutcome move(UUID actor, String name) throws SQLException;
    default MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride) throws SQLException {
        return requireBuiltinOverride ? new MoveOutcome(MoveResult.NOT_FOUND) : move(actor, name);
    }
    default MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride, CommandInput input)
            throws SQLException {
        return move(actor, name, requireBuiltinOverride);
    }
    default MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride, CommandInput input,
            ScriptInteraction interaction) throws SQLException {
        return move(actor, name, requireBuiltinOverride, input);
    }
    List<String> examine(UUID actor, String target, String pattern) throws SQLException;
    List<String> listObjects(UUID actor, String command, String argument) throws SQLException;
    String changeProperty(UUID actor, PropertyCommand command) throws SQLException;
    String changeFlag(UUID actor, FlagCommand command) throws SQLException;
    String build(UUID actor, String command, String argument) throws SQLException;
    List<String> scriptCommand(UUID actor, String option, String target, String argument) throws SQLException;
    ScriptDraft openScript(UUID actor, String target) throws SQLException;
    void saveScript(UUID actor, UUID script, ScriptLanguage language, String source) throws SQLException;
    List<String> capabilityCommand(UUID actor, String option, String principal, String argument) throws SQLException;
    default List<String> registrationCommand(UUID actor, String argument) throws SQLException {
        throw new UnsupportedOperationException("Registration is not supported.");
    }
    RoomAudience roomAudience(UUID actor) throws SQLException;
    void authorizeNotification(UUID actor, UUID target) throws SQLException;
}
