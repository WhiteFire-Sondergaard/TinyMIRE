package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.LegacyText.truncate;

import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The state of one MPI run, and the parser: a port of mesg_parse in legacy/src/msgparse.c.
 *
 * <p>Built-in functions receive the invocation and use it to evaluate their arguments,
 * reach variables and the world, and report errors. Quirks of the C original are kept on
 * purpose; each is marked "C quirk".
 */
final class Invocation {
    /** Deeper calls return their input as text. */
    static final int MAX_RECURSION = 26;
    /** MAX_MFUN_NAME_LEN: longest function or variable name. */
    static final int MAX_NAME_LENGTH = 16;
    static final int MAX_VARIABLES = 32;
    static final int MAX_FUNCTIONS = 32;
    static final int MAX_ARGS = 9;
    /** The pseudo-function that {&name} calls. */
    private static final String VARIABLE_FUNCTION = "SUBLIST";
    private static final Set<String> DESCRIPTION_FUNCTIONS = Set.of(
            "ADD", "SUBT", "MULT", "DIV", "MOD", "ABS", "SIGN",
            "MIN", "MAX", "ISNUM", "DIST", "DICE",
            "EQ", "NE", "GT", "LT", "GE", "LE", "NOT", "AND", "OR", "XOR",
            "IF", "DEFAULT", "LIT", "EVAL", "NL", "NULL",
            "V", "WITH", "SET", "INC", "DEC", "FUNC", "WHILE", "FOR", "FOREACH", "FILTER", "PARSE", "FOLD",
            "STRLEN", "MIDSTR", "INSTR", "SUBST", "STRIP", "TOLOWER", "TOUPPER",
            "RIGHT", "LEFT", "CENTER", "MKLIST", "COUNT", "SUBLIST", "LRAND", "LMEMBER",
            "COMMAS", "LCOMMON", "LREMOVE", "LSORT", "LUNION", "LUNIQUE", "SMATCH",
            "SECS", "TIME", "DATE", "TZOFFSET", "FTIME", "CONVTIME", "CONVSECS",
            "TIMESTR", "LTIMESTR", "STIMESTR",
            "PROP", "PROP!", "PROPDIR", "LISTPROPS", "STORE", "DELPROP", "INDEX", "INDEX!", "LIST", "CONCAT",
            "SELECT", "RAND", "TIMESUB", "EXEC", "EXEC!", "LEXEC",
            "NAME", "REF", "PRINT", "EXENV");

    static final class Variable {
        final String name;
        String value = "";

        Variable(String name) {
            this.name = name;
        }
    }

    private record UserFunction(String name, String body) {
    }

    /** The text being parsed and the position of the character being looked at. */
    private static final class Cursor {
        String buf;
        int pos;

        Cursor(String buf) {
            this.buf = buf;
        }
    }

    private final MpiEngine engine;
    private final List<Variable> variables = new ArrayList<>();
    private final List<UserFunction> userFunctions = new ArrayList<>();
    private final List<Notification> notifications = new ArrayList<>();
    private final DescriptionMpi.Identity descriptionIdentity;
    private final DescriptionMpi.Property descriptionProperty;
    private final MpiEnvironment environment;
    private final StringBuilder printed = new StringBuilder();
    private int recursion;
    private int instructions;
    private int patternWork;

    Invocation(MpiEngine engine, MpiRequest request) {
        this(engine, request, null, null, null);
    }

    Invocation(MpiEngine engine, MpiRequest request, DescriptionMpi.Identity descriptionIdentity,
            DescriptionMpi.Property descriptionProperty, MpiEnvironment environment) {
        this.engine = engine;
        this.descriptionIdentity = descriptionIdentity;
        this.descriptionProperty = descriptionProperty;
        this.environment = environment;
        defineVariable("how", request.how());
        defineVariable("cmd", request.cmd());
        defineVariable("arg", request.arg());
    }

    String runDescription(String source) {
        Context ctx = new Context(0, 1, 1);
        try {
            String result = parse(source, ctx);
            return checked(printed.toString() + result, ctx);
        } catch (MpiAbort abort) {
            throw new IllegalArgumentException("MPI description: " + abort.getMessage(), abort);
        }
    }

    private String checked(String text, Context ctx) {
        if (descriptionIdentity != null && text.getBytes(StandardCharsets.UTF_8).length >= BUFFER_LEN) {
            throw abort(ctx, "MPI", "Output or input limit exceeded.");
        }
        return text;
    }

    private void defineVariable(String name, String value) {
        Variable variable = new Variable(name);
        variable.value = value;
        variables.add(variable);
    }

    /** do_parse_mesg_2: runs the request's source with the trigger's permissions. */
    RunResult run(MpiRequest request) {
        Context ctx = new Context(request.player(), request.trigger(), request.trigger());
        try {
            String output = parse(request.source(), ctx);
            return new RunResult(output, notifications, instructions, false);
        } catch (MpiAbort abort) {
            return new RunResult("", notifications, instructions, true);
        }
    }

    // ----- services for built-in functions -----

    ObjectStore objects() {
        return engine.world().objects();
    }

    ObjectMatcher matcher() {
        return engine.world().matcher();
    }

    Authority authority() {
        return engine.world().authority();
    }

    PropertyStore properties() {
        return engine.world().properties();
    }

    PermissionPolicy permissions() {
        return engine.world().permissions();
    }

    /** C RANDOM(): a non-negative 31-bit integer. */
    int randomNumber() {
        return engine.random().nextInt() >>> 1;
    }

    boolean isDescription() {
        return descriptionIdentity != null;
    }

    void descriptionStore(String value, String path, String target) {
        descriptionProperty.store(value, path, target);
    }

    void descriptionDelete(String path, String target) {
        descriptionProperty.delete(path, target);
    }

    DescriptionMpi.ListSource descriptionExecutionList(String path, String target) {
        return descriptionProperty.openExecutionList(path, target);
    }

    DescriptionMpi.Executable descriptionExecutable(String operation, String path, String target) {
        return descriptionProperty.openExecutable(operation, path, target);
    }

    String descriptionListSelect(String path, String target, int position) {
        return descriptionProperty.listSelect(path, target, position);
    }

    boolean descriptionIsDirectory(String path, String target) {
        return descriptionProperty.isDirectory(path, target);
    }

    List<String> descriptionListDirectory(String path, String target) {
        return descriptionProperty.listDirectory(path, target);
    }

    String boundedResult(String text, Context ctx) {
        return truncate(checked(text, ctx));
    }

    /** The current time in the clock's zone, which is the server's local time. */
    ZonedDateTime now() {
        return ZonedDateTime.now(engine.clock());
    }

    void notify(int target, String text) {
        notifications.add(new Notification(target, truncate(text)));
    }

    /** ABORT_MPI: tells the player, then returns the error to throw. */
    MpiAbort abort(Context ctx, String functionName, String message) {
        notify(ctx.player(), how() + " {" + functionName + "}: " + message);
        return new MpiAbort(message);
    }

    Optional<String> getVariable(String name) {
        return findVariable(name).map(variable -> variable.value);
    }

    /** Changes a variable that is in scope; false if there is none of that name. */
    boolean trySetVariable(String name, String value) {
        Optional<Variable> found = findVariable(name);
        found.ifPresent(variable -> variable.value = truncate(value));
        return found.isPresent();
    }

    /** Brings a new, empty variable into scope. Pair with {@link #popVariable}. */
    Variable pushVariable(Context ctx, String functionName, String name) {
        if (name.length() > MAX_NAME_LENGTH) {
            throw abort(ctx, functionName, "Variable name too long.");
        }
        // C quirk: new_mvar checks varc > MAX, so one extra variable fits.
        if (variables.size() > MAX_VARIABLES) {
            throw abort(ctx, functionName, "Too many variables already defined.");
        }
        Variable variable = new Variable(name);
        variables.add(variable);
        return variable;
    }

    void setVariable(Variable variable, String value) {
        variable.value = truncate(value);
    }

    void patternStep(Context ctx) {
        if (++patternWork > 1_000_000) {
            throw abort(ctx, "SMATCH", "Pattern matching work limit exceeded.");
        }
    }

    void popVariable() {
        variables.removeLast();
    }

    void defineFunction(Context ctx, String name, String body) {
        if (name.length() > MAX_NAME_LENGTH) {
            throw abort(ctx, "FUNC", "Function Name too long.");
        }
        if (userFunctions.size() >= MAX_FUNCTIONS) {
            throw abort(ctx, "FUNC", "Too many functions defined.");
        }
        userFunctions.add(new UserFunction(name, body));
    }

    /** MesgParse plus CHECKRETURN: on failure, also reports which argument failed. */
    String parseArg(Context ctx, String text, String functionName, String label) {
        try {
            return parse(text, ctx);
        } catch (MpiAbort abort) {
            notify(ctx.player(), how() + " {" + functionName + "} (" + label + ")");
            throw abort;
        }
    }

    // ----- the parser -----

    String parse(String text, Context ctx) {
        recursion++;
        try {
            if (recursion > MAX_RECURSION) {
                if (descriptionIdentity != null) {
                    throw abort(ctx, "MPI", "Recursion limit exceeded.");
                }
                return truncate(text);
            }
            return parseText(truncate(checked(text, ctx)), ctx);
        } finally {
            recursion--;
        }
    }

    private String parseText(String text, Context ctx) {
        StringBuilder out = new StringBuilder();
        Cursor cursor = new Cursor(text);
        boolean literal = false;
        // C quirk: once the output fills, the rest of the text is silently not run.
        while (cursor.pos < cursor.buf.length()
                && (descriptionIdentity != null || out.length() < BUFFER_LEN - 1)) {
            char ch = cursor.buf.charAt(cursor.pos);
            if (ch == MpiSyntax.ESCAPE) {
                cursor.pos++;
                if (cursor.pos < cursor.buf.length()) {
                    char escaped = cursor.buf.charAt(cursor.pos);
                    out.append(escaped == 'r' ? '\r' : escaped);
                }
            } else if (ch == MpiSyntax.LITERAL) {
                literal = !literal;
            } else if (ch == MpiSyntax.LEAD && !literal) {
                parseBrace(cursor, ctx, out);
            } else {
                out.append(ch);
            }
            if (descriptionIdentity != null && out.length() >= BUFFER_LEN) {
                throw abort(ctx, "MPI", "Output limit exceeded.");
            }
            cursor.pos++;
        }
        return truncate(checked(out.toString(), ctx));
    }

    /** Handles the '{' under the cursor, leaving the cursor on the last character used. */
    private void parseBrace(Cursor cursor, Context ctx, StringBuilder out) {
        String buf = cursor.buf;
        int nameStart = cursor.pos + 1;
        if (nameStart < buf.length() && buf.charAt(nameStart) == MpiSyntax.LEAD) {
            out.append(MpiSyntax.LEAD);
            cursor.pos = nameStart;
            return;
        }
        int nameEnd = nameStart;
        while (nameEnd < buf.length() && isNameChar(buf.charAt(nameEnd))
                && nameEnd - nameStart < MAX_NAME_LENGTH) {
            nameEnd++;
        }
        if (!isCallStart(buf, nameStart, nameEnd)) {
            out.append(MpiSyntax.LEAD);
            // C quirk: the loop's pos++ then skips the character after the '{'.
            cursor.pos = nameStart;
            return;
        }
        String name = buf.substring(nameStart, nameEnd);
        if (isBuiltin(name)) {
            out.append(callBuiltin(name, cursor, nameEnd, ctx));
            return;
        }
        Optional<String> macro = name.isEmpty() ? Optional.empty() : findMacro(name, ctx);
        if (macro.isEmpty()) {
            throw abort(ctx, name, "Unrecognized function.");
        }
        expandMacro(macro.get(), cursor, nameEnd, ctx, name);
    }

    private static boolean isNameChar(char ch) {
        return ch != MpiSyntax.LEAD && ch != MpiSyntax.ARG_START && ch != MpiSyntax.ARG_END
                && !Character.isWhitespace(ch);
    }

    private static boolean isCallStart(String buf, int nameStart, int nameEnd) {
        if (nameEnd - nameStart >= MAX_NAME_LENGTH || nameEnd >= buf.length()) {
            return false;
        }
        char next = buf.charAt(nameEnd);
        return next == MpiSyntax.ARG_START || next == MpiSyntax.ARG_END;
    }

    private boolean isBuiltin(String name) {
        return isVariableReference(name) || (!name.isEmpty()
                && (functions().containsKey(LegacyText.upper(name))
                    || descriptionIdentity != null
                        && (name.equalsIgnoreCase("PRINT") || name.equalsIgnoreCase("EXENV"))));
    }

    private static boolean isVariableReference(String name) {
        return name.startsWith("&");
    }

    private String callBuiltin(String name, Cursor cursor, int nameEnd, Context ctx) {
        boolean isVariable = isVariableReference(name);
        String key = isVariable ? VARIABLE_FUNCTION : LegacyText.upper(name);
        if (descriptionIdentity != null && !DESCRIPTION_FUNCTIONS.contains(key)) {
            throw abort(ctx, name, "Function is unavailable in descriptions.");
        }
        FunctionSpec spec;
        if (descriptionIdentity != null && key.equals("PRINT")) {
            spec = new FunctionSpec("PRINT", (mpi, context, args) -> {
                printed.append(args.getFirst());
                checked(printed.toString(), context);
                return "";
            }, true, false, false, 1, 1);
        } else if (descriptionIdentity != null && key.equals("EXENV")) {
            spec = new FunctionSpec(key, (mpi, context, args) ->
                    environment.read(args.getFirst(), args.size() > 1 ? args.get(1) : ""),
                    true, false, true, 1, 2);
        } else if (descriptionIdentity != null && (key.equals("NAME") || key.equals("REF"))) {
            spec = new FunctionSpec(key, (mpi, context, args) ->
                    descriptionIdentity.resolve(key, args.getFirst()), true, false, true, 1, 1);
        } else if (descriptionIdentity != null
                && (key.equals("PROP") || key.equals("PROP!") || key.equals("INDEX") || key.equals("INDEX!")
                    || key.equals("LIST") || key.equals("CONCAT"))) {
            spec = new FunctionSpec(key, (mpi, context, args) ->
                    descriptionProperty.read(key, args.getFirst(), args.size() > 1 ? args.get(1) : "this"),
                    true, key.equals("INDEX") || key.equals("INDEX!"), true, 1, 2);
        } else {
            spec = functions().get(key);
        }
        String shownName = isVariable ? name : spec.name();
        instructions++;
        if (instructions > engine.maxCommands()) {
            throw abort(ctx, shownName, "Instruction limit exceeded.");
        }
        List<String> args = readArgs(cursor, nameEnd, spec.maxArgs(), isVariable, ctx, name);
        if (isVariable) {
            String value = getVariable(name.substring(1))
                    .orElseThrow(() -> abort(ctx, name, "Unrecognized variable."));
            args.addFirst(value);
        }
        int firstRawArg = isVariable ? 1 : 0;
        for (int i = firstRawArg; i < args.size(); i++) {
            if (spec.strip()) {
                args.set(i, LegacyText.strip(args.get(i), ' '));
            }
            if (spec.preparse()) {
                args.set(i, parseArg(ctx, args.get(i), shownName, "arg " + (i + 1)));
            }
        }
        if (args.size() < spec.minArgs()) {
            throw abort(ctx, shownName, "Too few arguments");
        }
        if (spec.maxArgs() > 0 && args.size() > spec.maxArgs()) {
            throw abort(ctx, shownName, "Too many arguments");
        }
        String result = truncate(checked(spec.body().call(this, ctx, args), ctx));
        return spec.postparse() ? parseArg(ctx, result, shownName, "returned string") : result;
    }

    /** Reads a call's raw arguments, moving the cursor to its closing brace. */
    private List<String> readArgs(Cursor cursor, int nameEnd, int maxArgs, boolean isVariable,
                                  Context ctx, String name) {
        cursor.pos = nameEnd;
        if (cursor.buf.charAt(nameEnd) == MpiSyntax.ARG_END) {
            return new ArrayList<>();
        }
        int limit;
        if (maxArgs < 0) {
            limit = -maxArgs + (isVariable ? 1 : 0);
        } else {
            limit = isVariable ? MAX_ARGS - 1 : MAX_ARGS;
        }
        MpiSyntax.SplitArgs split = MpiSyntax.splitArgs(cursor.buf, nameEnd + 1, limit)
                .orElseThrow(() -> abort(ctx, name, "End brace not found."));
        cursor.pos = split.closingBrace();
        return new ArrayList<>(split.args());
    }

    // ----- macros and {func} definitions -----

    /** A {func} definition, then a _msgmacs property on the trigger's owner, the trigger, then #0. */
    private Optional<String> findMacro(String name, Context ctx) {
        for (UserFunction function : userFunctions.reversed()) {
            if (function.name().equalsIgnoreCase(name) && !function.body().isEmpty()) {
                return Optional.of(function.body());
            }
        }
        if (descriptionIdentity != null) return descriptionProperty.findMacro(name);
        String property = "_msgmacs/" + name;
        for (int holder : List.of(objects().owner(ctx.trigger()), ctx.trigger(), 0)) {
            if (objects().exists(holder)) {
                String body = properties().get(holder, property);
                if (!body.isEmpty()) {
                    return Optional.of(body);
                }
            }
        }
        return Optional.empty();
    }

    /** Splices the expanded macro in place of the call; parsing resumes at its start. */
    private void expandMacro(String macro, Cursor cursor, int nameEnd, Context ctx, String name) {
        if (descriptionIdentity != null && ++instructions > engine.maxCommands()) {
            throw abort(ctx, name, "Instruction limit exceeded.");
        }
        String buf = cursor.buf;
        List<String> args;
        int restStart;
        if (buf.charAt(nameEnd) == MpiSyntax.ARG_END) {
            args = List.of();
            restStart = nameEnd + 1;
        } else {
            MpiSyntax.SplitArgs split = MpiSyntax.splitArgs(buf, nameEnd + 1, MAX_ARGS)
                    .orElseThrow(() -> abort(ctx, name, "End brace not found."));
            args = split.args();
            restStart = split.closingBrace() + 1;
        }
        int resume = nameEnd + 1;
        String expansion;
        try {
            expansion = MpiSyntax.substituteMacroArgs(macro, args,
                    descriptionIdentity == null ? Integer.MAX_VALUE : BUFFER_LEN - 1);
        } catch (IllegalArgumentException e) {
            throw abort(ctx, name, "Output limit exceeded.");
        }
        cursor.buf = boundedResult(buf.substring(0, resume) + expansion + buf.substring(restStart), ctx);
        cursor.pos = resume - 1;
    }

    // ----- internals -----

    private Map<String, FunctionSpec> functions() {
        return engine.functions();
    }

    private String how() {
        return getVariable("how").orElse("");
    }

    private Optional<Variable> findVariable(String name) {
        for (Variable variable : variables.reversed()) {
            if (variable.name.equalsIgnoreCase(name)) {
                return Optional.of(variable);
            }
        }
        return Optional.empty();
    }
}
