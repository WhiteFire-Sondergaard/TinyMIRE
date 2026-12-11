package org.tinymire.mpi;

import java.util.List;

/** Resolving object arguments and the permission checks around them (msgparse.c). */
final class ObjectAccess {
    /** How an argument naming an object is resolved. */
    @FunctionalInterface
    interface Resolver {
        int resolve(Invocation mpi, Context ctx, String text);
    }

    private ObjectAccess() {
    }

    /** mesg_dbref_raw: anything that is not a real object becomes UNKNOWN. */
    static int matchAny(Invocation mpi, Context ctx, String text) {
        int dbref = mpi.matcher().match(text, ctx.player(), ctx.trigger());
        return dbref >= 0 && mpi.objects().exists(dbref) ? dbref : Dbref.UNKNOWN;
    }

    /** mesg_dbref: a match the policy lets the code read, else PERMDENIED. */
    static int matchReadable(Invocation mpi, Context ctx, String text) {
        int dbref = matchAny(mpi, ctx, text);
        if (dbref == Dbref.UNKNOWN) {
            return dbref;
        }
        return mpi.permissions().mayRead(ctx.perms(), dbref) ? dbref : Dbref.PERMDENIED;
    }

    /** mesg_dbref_write: a match the policy lets the code write, else PERMDENIED. */
    static int matchWritable(Invocation mpi, Context ctx, String text) {
        int dbref = matchAny(mpi, ctx, text);
        if (dbref == Dbref.UNKNOWN) {
            return dbref;
        }
        return mpi.permissions().mayWrite(ctx.perms(), dbref) ? dbref : Dbref.PERMDENIED;
    }

    /** Aborts unless the match found an object the code may use. */
    static int require(Invocation mpi, Context ctx, int dbref, String functionName) {
        return require(mpi, ctx, dbref, functionName, "");
    }

    static int require(Invocation mpi, Context ctx, int dbref, String functionName, String suffix) {
        if (dbref == Dbref.UNKNOWN) {
            throw mpi.abort(ctx, functionName, "Match failed." + suffix);
        }
        if (dbref == Dbref.PERMDENIED) {
            throw mpi.abort(ctx, functionName, "Permission denied." + suffix);
        }
        return dbref;
    }

    /** The object an optional argument names, or the trigger object if it is absent. */
    static int optionalObjectArg(Invocation mpi, Context ctx, List<String> args, int position,
                                 String functionName, Resolver resolver) {
        int dbref = args.size() > position
                ? resolver.resolve(mpi, ctx, args.get(position))
                : ctx.trigger();
        return require(mpi, ctx, dbref, functionName);
    }

    /** ref2str: players show as *name, everything else as #dbref. */
    static String reference(ObjectStore objects, int dbref) {
        if (dbref >= 0 && objects.exists(dbref) && objects.type(dbref) == ObjectType.PLAYER) {
            return "*" + objects.name(dbref);
        }
        return Dbref.format(dbref);
    }
}
