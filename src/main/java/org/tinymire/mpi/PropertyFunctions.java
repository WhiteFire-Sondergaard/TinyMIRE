package org.tinymire.mpi;

import static org.tinymire.mpi.ObjectAccess.optionalObjectArg;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Reading, writing and running properties and property lists. */
final class PropertyFunctions {
    private PropertyFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("PROP", PropertyFunctions::prop);
        into.put("PROP!", PropertyFunctions::propStrict);
        into.put("PROPDIR", PropertyFunctions::propdir);
        into.put("LISTPROPS", PropertyFunctions::listprops);
        into.put("STORE", PropertyFunctions::store);
        into.put("DELPROP", PropertyFunctions::delprop);
        into.put("INDEX", PropertyFunctions::index);
        into.put("EXEC", PropertyFunctions::exec);
        into.put("EXEC!", PropertyFunctions::execStrict);
        into.put("LEXEC", PropertyFunctions::lexec);
        into.put("LIST", (mpi, ctx, args) -> joinedList(mpi, ctx, args, "LIST", PropertyAccess.Join.LINES));
        into.put("CONCAT", (mpi, ctx, args) -> joinedList(mpi, ctx, args, "CONCAT", PropertyAccess.Join.SPACES));
        into.put("RAND", PropertyFunctions::rand);
        into.put("SELECT", PropertyFunctions::select);
        into.put("TIMESUB", PropertyFunctions::timesub);
    }

    private static String prop(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, "PROP", ObjectAccess::matchReadable);
        return PropertyAccess.readInherited(mpi, ctx, holder, args.get(0))
                .orElseThrow(() -> mpi.abort(ctx, "PROP", "Failed read."));
    }

    private static String propStrict(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, "PROP", ObjectAccess::matchReadable);
        return PropertyAccess.readStrict(mpi, ctx, holder, args.get(0))
                .orElseThrow(() -> mpi.abort(ctx, "PROP", "Failed read."));
    }

    private static String propdir(Invocation mpi, Context ctx, List<String> args) {
        String path = args.getFirst();
        if (mpi.isDescription()) {
            return mpi.descriptionIsDirectory(path, target(args)) ? "1" : "0";
        }
        int holder = optionalObjectArg(mpi, ctx, args, 1, "PROPDIR", ObjectAccess::matchReadable);
        return standaloneChildren(mpi, ctx, holder, path, "PROPDIR", true).isEmpty() ? "0" : "1";
    }

    private static String listprops(Invocation mpi, Context ctx, List<String> args) {
        String path = args.getFirst();
        List<String> children;
        if (mpi.isDescription()) {
            children = mpi.descriptionListDirectory(path, target(args));
        } else {
            int holder = optionalObjectArg(mpi, ctx, args, 1, "LISTPROPS", ObjectAccess::matchReadable);
            children = standaloneChildren(mpi, ctx, holder, path, "LISTPROPS", false);
        }
        String prefix = path.isEmpty() ? "/" : path.endsWith("/") ? path : path + "/";
        String pattern = args.size() > 2 ? args.get(2) : null;
        StringBuilder result = new StringBuilder();
        int bytes = 0;
        for (String childPath : children) {
            String child = childPath.substring(childPath.lastIndexOf('/') + 1);
            if (pattern != null && !MpiPattern.matches(mpi, ctx, child, pattern)) continue;
            String item = prefix + child;
            int itemBytes = item.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + itemBytes + 2 > 512) {
                throw mpi.abort(ctx, "LISTPROPS", "List too long.");
            }
            if (!result.isEmpty()) {
                result.append('\r');
                bytes++;
            }
            result.append(item);
            bytes += itemBytes;
        }
        return result.toString();
    }

    private static String target(List<String> args) {
        return args.size() > 1 ? args.get(1) : "this";
    }

    private static List<String> standaloneChildren(Invocation mpi, Context ctx, int holder, String path,
            String function, boolean directoryOnly) {
        String directory = PropertyNames.normalized(path);
        if (!mpi.permissions().mayRead(ctx.perms(), holder)
                || !mpi.permissions().mayReadProperty(ctx.perms(), holder, directory)) {
            throw mpi.abort(ctx, function, "Permission denied.");
        }
        String prefix = directory.isEmpty() ? "" : directory + "/";
        List<String> paths;
        try {
            paths = mpi.properties().listPaths(holder);
        } catch (UnsupportedOperationException e) {
            throw mpi.abort(ctx, function, "Property discovery is unavailable.");
        }
        Map<String, String> children = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int count = 0;
        for (String stored : paths) {
            String candidate = PropertyNames.withoutLeadingSlashes(stored);
            if (!candidate.regionMatches(true, 0, prefix, 0, prefix.length())
                    || candidate.length() <= prefix.length()
                    || !mpi.permissions().mayReadProperty(ctx.perms(), holder, candidate)) continue;
            if (++count > 4096) throw mpi.abort(ctx, function, "Property discovery limit exceeded.");
            String remainder = candidate.substring(prefix.length());
            int slash = remainder.indexOf('/');
            if (directoryOnly) return List.of(candidate);
            String child = slash < 0 ? remainder : remainder.substring(0, slash);
            String childPath = candidate.substring(0, prefix.length()) + child;
            if (!child.isEmpty() && mpi.permissions().mayReadProperty(ctx.perms(), holder, childPath)) {
                children.putIfAbsent(child, childPath);
            }
        }
        return new ArrayList<>(children.values());
    }

    /** {store:value,name,object} returns the value it stored. */
    private static String store(Invocation mpi, Context ctx, List<String> args) {
        if (mpi.isDescription()) {
            mpi.descriptionStore(args.get(0), args.get(1), args.size() > 2 ? args.get(2) : "this");
            return args.get(0);
        }
        int holder = optionalObjectArg(mpi, ctx, args, 2, "STORE", ObjectAccess::matchWritable);
        if (!PropertyAccess.write(mpi, ctx, holder, args.get(1), args.get(0))) {
            throw mpi.abort(ctx, "STORE", "Permission denied.");
        }
        return args.get(0);
    }

    private static String delprop(Invocation mpi, Context ctx, List<String> args) {
        if (mpi.isDescription()) {
            mpi.descriptionDelete(args.getFirst(), target(args));
            return "";
        }
        int holder = optionalObjectArg(mpi, ctx, args, 1, "DELPROP", ObjectAccess::matchWritable);
        try {
            if (!PropertyAccess.deleteTree(mpi, ctx, holder, args.get(0))) {
                throw mpi.abort(ctx, "DELPROP", "Permission denied.");
            }
        } catch (UnsupportedOperationException e) {
            throw mpi.abort(ctx, "DELPROP", "Atomic property tree deletion is unavailable.");
        }
        return "";
    }

    /** Reads the property the first property names; the registry then evaluates it. */
    private static String index(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, "INDEX", ObjectAccess::matchReadable);
        String pointer = PropertyAccess.readInherited(mpi, ctx, holder, args.get(0))
                .orElseThrow(() -> mpi.abort(ctx, "INDEX", "Failed read."));
        if (pointer.isEmpty()) {
            return "";
        }
        return PropertyAccess.readInherited(mpi, ctx, holder, pointer)
                .orElseThrow(() -> mpi.abort(ctx, "INDEX", "Failed read."));
    }

    private static String exec(Invocation mpi, Context ctx, List<String> args) {
        if (mpi.isDescription()) return descriptionExec(mpi, ctx, args, "EXEC");
        int holder = optionalObjectArg(mpi, ctx, args, 1, "EXEC", ObjectAccess::matchWritable);
        String name = PropertyNames.withoutLeadingSlashes(args.get(0));
        String code = PropertyAccess.readInherited(mpi, ctx, holder, name)
                .orElseThrow(() -> mpi.abort(ctx, "EXEC", "Failed read."));
        return runAs(mpi, ctx, holder, name, code, "EXEC", "propval");
    }

    private static String execStrict(Invocation mpi, Context ctx, List<String> args) {
        if (mpi.isDescription()) return descriptionExec(mpi, ctx, args, "EXEC!");
        int holder = optionalObjectArg(mpi, ctx, args, 1, "EXEC!", ObjectAccess::matchWritable);
        String name = PropertyNames.withoutLeadingSlashes(args.get(0));
        String code = PropertyAccess.readStrict(mpi, ctx, holder, name)
                .orElseThrow(() -> mpi.abort(ctx, "EXEC!", "Failed read."));
        return runAs(mpi, ctx, holder, name, code, "EXEC!", "propval");
    }

    private static String lexec(Invocation mpi, Context ctx, List<String> args) {
        if (mpi.isDescription()) return descriptionExec(mpi, ctx, args, "LEXEC");
        int holder = optionalObjectArg(mpi, ctx, args, 1, "LEXEC", ObjectAccess::matchWritable);
        String name = PropertyNames.withoutLeadingSlashes(args.get(0));
        String code = PropertyAccess.joinResolvedList(mpi, ctx, holder, name, PropertyAccess.Join.NOTHING)
                .orElseThrow(() -> mpi.abort(ctx, "LEXEC", "Failed list read."));
        return runAs(mpi, ctx, holder, name, code, "LEXEC", "listval");
    }

    private static String descriptionExec(Invocation mpi, Context ctx, List<String> args, String operation) {
        try (DescriptionMpi.Executable code = mpi.descriptionExecutable(operation, args.getFirst(), target(args))) {
            return mpi.parseArg(ctx, code.text(), operation, "property");
        }
    }

    /** Runs code read from a property, with that object as {@code this}. */
    private static String runAs(Invocation mpi, Context ctx, int holder, String propName, String code,
                                String functionName, String label) {
        int perms = mpi.permissions().permsForStoredCode(holder, propName, ctx.trigger());
        Context inner = new Context(ctx.player(), holder, perms);
        return mpi.parseArg(inner, code, functionName, label);
    }

    private static String joinedList(Invocation mpi, Context ctx, List<String> args, String name,
                                     PropertyAccess.Join join) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, name, ObjectAccess::matchReadable);
        return PropertyAccess.joinResolvedList(mpi, ctx, holder, args.get(0), join)
                .orElseThrow(() -> mpi.abort(ctx, name, "Failed list read."));
    }

    /** A random item of a property list; the registry then evaluates it. */
    private static String rand(Invocation mpi, Context ctx, List<String> args) {
        DescriptionMpi.ListSource list = listSource(mpi, ctx, args, 0, "RAND");
        int count = list.count();
        if (count == 0) {
            throw mpi.abort(ctx, "RAND", "Failed list read.");
        }
        int position = (mpi.randomNumber() / 256) % count + 1;
        return mpi.isDescription() ? list.executableItem(position) : list.item(position);
    }

    private static String select(Invocation mpi, Context ctx, List<String> args) {
        int position = LegacyText.atoi(args.getFirst());
        if (mpi.isDescription()) {
            return mpi.descriptionListSelect(args.get(1), args.size() > 2 ? args.get(2) : "this", position);
        }
        DescriptionMpi.ListSource list = listSource(mpi, ctx, args, 1, "SELECT");
        for (int attempts = 0; attempts < 1000; attempts++) {
            String item = list.item(position);
            if (!item.isEmpty() || position <= 0) return item;
            position--;
        }
        return "";
    }

    private static String timesub(Invocation mpi, Context ctx, List<String> args) {
        int period = LegacyText.atoi(args.get(0));
        int offset = LegacyText.atoi(args.get(1));
        DescriptionMpi.ListSource list = listSource(mpi, ctx, args, 2, "TIMESUB");
        int count = list.count();
        if (count == 0) throw mpi.abort(ctx, "TIMESUB", "Failed list read.");
        if (period < 1) throw mpi.abort(ctx, "TIMESUB", "Time period too short.");
        long slot = ((mpi.now().toEpochSecond() + offset) % period) * count / period;
        int position = (int) Math.abs(slot) + 1;
        return mpi.isDescription() ? list.executableItem(position) : list.item(position);
    }

    private static DescriptionMpi.ListSource listSource(Invocation mpi, Context ctx, List<String> args, int pathArg,
            String function) {
        String path = args.get(pathArg);
        if (mpi.isDescription()) {
            String target = args.size() > pathArg + 1 ? args.get(pathArg + 1) : "this";
            return mpi.descriptionExecutionList(path, target);
        }
        int holder = optionalObjectArg(mpi, ctx, args, pathArg + 1, function, ObjectAccess::matchReadable);
        return PropertyAccess.resolveList(mpi, ctx, holder, path, function);
    }
}
