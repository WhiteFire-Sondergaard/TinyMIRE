package org.tinymire.mpi;

import static org.tinymire.mpi.ObjectAccess.optionalObjectArg;

import java.util.List;
import java.util.Map;
import java.util.Optional;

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
        int holder = optionalObjectArg(mpi, ctx, args, 1, "RAND", ObjectAccess::matchReadable);
        int count = PropertyAccess.listCount(mpi, ctx, holder, args.get(0));
        if (count == 0) {
            throw mpi.abort(ctx, "RAND", "Failed list read.");
        }
        int position = (mpi.randomNumber() / 256) % count + 1;
        Optional<String> item = PropertyAccess.listItem(mpi, ctx, holder, args.get(0), position);
        return item.orElseThrow(() -> mpi.abort(ctx, "RAND", "Failed list read."));
    }
}
