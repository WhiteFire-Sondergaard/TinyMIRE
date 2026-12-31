package org.tinymire.mpi;

import static org.tinymire.mpi.ObjectAccess.optionalObjectArg;

import java.util.List;
import java.util.Map;

/** Reading, writing and running properties and property lists. */
final class PropertyFunctions {
    private PropertyFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("PROP", PropertyFunctions::prop);
        into.put("PROP!", PropertyFunctions::propStrict);
        into.put("STORE", PropertyFunctions::store);
        into.put("DELPROP", PropertyFunctions::delprop);
        into.put("INDEX", PropertyFunctions::index);
        into.put("EXEC", PropertyFunctions::exec);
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

    /** {store:value,name,object} returns the value it stored. */
    private static String store(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 2, "STORE", ObjectAccess::matchWritable);
        if (!PropertyAccess.write(mpi, ctx, holder, args.get(1), args.get(0))) {
            throw mpi.abort(ctx, "STORE", "Permission denied.");
        }
        return args.get(0);
    }

    private static String delprop(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, "DELPROP", ObjectAccess::matchWritable);
        if (!PropertyAccess.write(mpi, ctx, holder, args.get(0), "")) {
            throw mpi.abort(ctx, "DELPROP", "Permission denied.");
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
        int holder = optionalObjectArg(mpi, ctx, args, 1, "EXEC", ObjectAccess::matchWritable);
        String name = PropertyNames.withoutLeadingSlashes(args.get(0));
        String code = PropertyAccess.readInherited(mpi, ctx, holder, name)
                .orElseThrow(() -> mpi.abort(ctx, "EXEC", "Failed read."));
        return runAs(mpi, ctx, holder, name, code, "EXEC", "propval");
    }

    private static String lexec(Invocation mpi, Context ctx, List<String> args) {
        int holder = optionalObjectArg(mpi, ctx, args, 1, "LEXEC", ObjectAccess::matchWritable);
        String name = PropertyNames.withoutLeadingSlashes(args.get(0));
        String code = PropertyAccess.joinList(mpi, ctx, holder, name, PropertyAccess.Join.NOTHING)
                .orElseThrow(() -> mpi.abort(ctx, "LEXEC", "Failed list read."));
        return runAs(mpi, ctx, holder, name, code, "LEXEC", "listval");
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
        return PropertyAccess.joinList(mpi, ctx, holder, args.get(0), join)
                .orElseThrow(() -> mpi.abort(ctx, name, "Failed list read."));
    }

    /** A random item of a property list; the registry then evaluates it. */
    private static String rand(Invocation mpi, Context ctx, List<String> args) {
        ListSource list = listSource(mpi, ctx, args, 0, "RAND");
        int count = list.count();
        if (count == 0) {
            throw mpi.abort(ctx, "RAND", "Failed list read.");
        }
        int position = (mpi.randomNumber() / 256) % count + 1;
        return list.item(position);
    }

    private static String select(Invocation mpi, Context ctx, List<String> args) {
        int position = LegacyText.atoi(args.getFirst());
        if (mpi.isDescription()) {
            return mpi.descriptionListSelect(args.get(1), args.size() > 2 ? args.get(2) : "this", position);
        }
        ListSource list = listSource(mpi, ctx, args, 1, "SELECT");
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
        ListSource list = listSource(mpi, ctx, args, 2, "TIMESUB");
        int count = list.count();
        if (count == 0) throw mpi.abort(ctx, "TIMESUB", "Failed list read.");
        if (period < 1) throw mpi.abort(ctx, "TIMESUB", "Time period too short.");
        long slot = ((mpi.now().toEpochSecond() + offset) % period) * count / period;
        return list.item((int) Math.abs(slot) + 1);
    }

    private interface ListSource {
        int count();
        String item(int position);
    }

    private static ListSource listSource(Invocation mpi, Context ctx, List<String> args, int pathArg,
            String function) {
        String path = args.get(pathArg);
        if (mpi.isDescription()) {
            String target = args.size() > pathArg + 1 ? args.get(pathArg + 1) : "this";
            return new ListSource() {
                public int count() { return mpi.descriptionListCount(path, target); }
                public String item(int position) { return mpi.descriptionListItem(path, target, position); }
            };
        }
        int holder = optionalObjectArg(mpi, ctx, args, pathArg + 1, function, ObjectAccess::matchReadable);
        return new ListSource() {
            public int count() { return PropertyAccess.listCount(mpi, ctx, holder, path); }
            public String item(int position) {
                return PropertyAccess.listItem(mpi, ctx, holder, path, position)
                        .orElseThrow(() -> mpi.abort(ctx, function, "Failed list read."));
            }
        };
    }
}
