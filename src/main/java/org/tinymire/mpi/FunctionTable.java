package org.tinymire.mpi;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Every legacy function name with its evaluation flags, and the bodies implemented so far. */
final class FunctionTable {
    /**
     * Copied from legacy/include/mfunlist.h. Each entry: name, preparse, postparse, strip,
     * minimum and maximum argument counts.
     */
    private static final String LEGACY_TABLE = """
            ABS 1 0 1 1 1      ADD 1 0 1 2 9      AND 0 0 1 2 9      AWAKE 1 0 1 1 1
            CENTER 1 0 0 1 3   COMMAS 0 0 0 1 4   CONCAT 1 0 1 1 2   CONTAINS 1 0 1 1 2
            CONTENTS 1 0 1 1 2 CONTROLS 1 0 1 1 2 CONVSECS 1 0 1 1 1 CONVTIME 1 0 1 1 1
            COUNT 1 0 0 1 2    CREATED 1 0 1 1 1  DATE 1 0 1 0 1     DBEQ 1 0 1 2 2
            DEBUG 0 0 0 1 1    DEBUGIF 0 0 0 2 2  DEC 1 0 1 1 2      DEFAULT 0 0 0 2 2
            DELAY 1 0 1 2 2    DELPROP 1 0 1 1 2    DICE 1 0 1 1 3     DIST 1 0 1 2 6
            DIV 1 0 1 2 9      EQ 1 0 0 2 2       EVAL 1 1 0 1 1     EXEC 1 0 1 1 2
            EXEC! 1 0 1 1 2    EXITS 1 0 1 1 1     FILTER 0 0 0 3 5   FLAGS 1 0 1 1 1
            FOLD 0 0 0 4 5     FOR 0 0 0 5 5       FORCE 1 0 1 2 2    FOREACH 0 0 0 3 4
            FOX 0 0 0 0 0      FTIME 1 0 0 1 3     FULLNAME 1 0 1 1 1 FUNC 0 0 1 2 9
            GE 1 0 1 2 2       GT 1 0 1 2 2       HOLDS 1 0 1 1 2   IDLE 1 0 1 1 1
            IF 0 0 0 2 3       INC 1 0 1 1 2      INDEX 1 1 1 1 2   INDEX! 1 1 1 1 2
            INSTR 1 0 0 2 2    ISDBREF 1 0 1 1 1  ISNUM 1 0 1 1 1  ISTYPE 1 0 1 2 2
            KILL 1 0 1 1 1     LASTUSED 1 0 1 1 1 LCOMMON 1 0 0 2 2 LE 1 0 1 2 2
            LEFT 1 0 0 1 3     LEXEC 1 0 1 1 2    LINKS 1 0 1 1 1    LIST 1 0 1 1 2
            LISTPROPS 1 0 1 1 3 LIT 0 0 0 1 -1     LMEMBER 1 0 0 2 3 LOC 1 0 1 1 1
            LOCKED 1 0 1 2 2   LRAND 1 0 0 1 2     LREMOVE 1 0 0 2 2 LSORT 0 0 0 1 4
            LT 1 0 1 2 2       LTIMESTR 1 0 1 1 1 LUNION 1 0 0 2 2  LUNIQUE 1 0 0 1 1
            MAX 1 0 1 2 2      MIDSTR 1 0 0 2 3    MIN 1 0 1 2 2    MKLIST 1 0 0 0 9
            MOD 1 0 1 2 9      MODIFIED 1 0 1 1 1  MONEY 1 0 1 1 1  MUCKNAME 0 0 0 0 0
            MUF 1 0 0 2 2      MULT 1 0 1 2 9      NAME 1 0 1 1 1    NE 1 0 0 2 2
            NEARBY 1 0 1 1 2  NL 0 0 0 0 0        NOT 1 0 1 1 1    NULL 1 0 0 0 9
            ONLINE 0 0 0 0 0   ONTIME 1 0 1 1 1    OR 0 0 1 2 9      OTELL 1 0 0 1 3
            OWNER 1 0 1 1 1   PARSE 0 0 0 3 5     PRONOUNS 1 0 0 1 2 PROP 1 0 1 1 2
            PROP! 1 0 1 1 2   PROPDIR 1 0 1 1 2   RAND 1 1 1 1 2    RIGHT 1 0 0 1 3
            REF 1 0 1 1 1     SECS 0 0 0 0 0      SELECT 1 0 1 2 3  SET 1 0 0 2 2
            SIGN 1 0 1 1 1    SMATCH 1 0 0 2 2    STIMESTR 1 0 1 1 1 STORE 1 0 1 2 3
            STRIP 1 0 0 1 -1  STRLEN 1 0 0 1 1    SUBLIST 1 0 0 1 4 SUBST 1 0 0 3 3
            SUBT 1 0 1 2 9    TESTLOCK 1 0 1 2 4  TELL 1 0 0 1 2    TIME 1 0 1 0 1
            TIMESTR 1 0 1 1 1 TIMESUB 1 1 1 3 4  TOLOWER 1 0 0 1 1 TOUPPER 1 0 0 1 1
            TYPE 1 0 1 1 1    TZOFFSET 0 0 0 0 0  USECOUNT 1 0 1 1 1 V 1 0 1 1 1
            VERSION 0 0 0 0 0 WHILE 0 0 0 2 2     WITH 0 0 0 3 9    XOR 1 0 1 2 2
            """;
    private static final int FIELDS_PER_ENTRY = 6;

    private FunctionTable() {
    }

    /**
     * Every legacy name maps to a spec, so unimplemented names still parse and count as
     * instructions; calling one aborts with "Not implemented."
     */
    static Map<String, FunctionSpec> build() {
        Map<String, MpiFunction> bodies = implementedBodies();
        Map<String, FunctionSpec> specs = new HashMap<>();
        String[] fields = LEGACY_TABLE.strip().split("\\s+");
        for (int offset = 0; offset < fields.length; offset += FIELDS_PER_ENTRY) {
            String name = fields[offset];
            MpiFunction body = bodies.getOrDefault(name, notImplemented(name));
            specs.put(name, new FunctionSpec(name, body,
                    isSet(fields[offset + 1]), isSet(fields[offset + 2]), isSet(fields[offset + 3]),
                    Integer.parseInt(fields[offset + 4]), Integer.parseInt(fields[offset + 5])));
        }
        Set<String> unlisted = new HashSet<>(bodies.keySet());
        unlisted.removeAll(specs.keySet());
        if (!unlisted.isEmpty()) {
            throw new IllegalStateException("Implemented but missing from the legacy table: " + unlisted);
        }
        // TinyMIRE extends the legacy zero-argument form.
        specs.put("TZOFFSET", new FunctionSpec("TZOFFSET", bodies.get("TZOFFSET"), true, false, true, 0, 2));
        return Map.copyOf(specs);
    }

    private static Map<String, MpiFunction> implementedBodies() {
        Map<String, MpiFunction> bodies = new HashMap<>();
        ControlFunctions.register(bodies);
        LogicFunctions.register(bodies);
        TextFunctions.register(bodies);
        ListFunctions.register(bodies);
        PropertyFunctions.register(bodies);
        ObjectFunctions.register(bodies);
        OutputFunctions.register(bodies);
        TimeFunctions.register(bodies);
        return bodies;
    }

    private static boolean isSet(String flag) {
        return flag.equals("1");
    }

    private static MpiFunction notImplemented(String name) {
        return (mpi, ctx, args) -> {
            throw mpi.abort(ctx, name, "Not implemented.");
        };
    }
}
