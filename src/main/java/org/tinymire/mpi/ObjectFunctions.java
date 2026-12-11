package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.isNumber;
import static org.tinymire.mpi.LogicFunctions.bool;
import static org.tinymire.mpi.ObjectAccess.matchAny;
import static org.tinymire.mpi.ObjectAccess.reference;
import static org.tinymire.mpi.ObjectAccess.require;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** Matching objects and reading their names, types, places and owners. */
final class ObjectFunctions {
    private ObjectFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("REF", ObjectFunctions::ref);
        into.put("ISDBREF", ObjectFunctions::isdbref);
        into.put("NAME", ObjectFunctions::name);
        into.put("FULLNAME", (mpi, ctx, args) ->
                mpi.objects().name(require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "NAME")));
        into.put("LOC", (mpi, ctx, args) -> {
            int dbref = require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "LOC");
            return reference(mpi.objects(), mpi.objects().location(dbref));
        });
        into.put("OWNER", ObjectFunctions::owner);
        into.put("CONTROLS", ObjectFunctions::controls);
        into.put("DBEQ", ObjectFunctions::dbeq);
        into.put("TYPE", (mpi, ctx, args) -> typeName(mpi, ctx, args.get(0)));
        into.put("ISTYPE", (mpi, ctx, args) ->
                bool(typeName(mpi, ctx, args.get(0)).equalsIgnoreCase(args.get(1))));
        into.put("CONTENTS", ObjectFunctions::contents);
        into.put("EXITS", ObjectFunctions::exits);
    }

    /** A #number is returned as given, without checking the object exists. */
    private static String ref(Invocation mpi, Context ctx, List<String> args) {
        Optional<Integer> written = writtenDbref(args.get(0));
        if (written.isPresent()) {
            return Dbref.format(written.get());
        }
        int dbref = matchAny(mpi, ctx, args.get(0));
        return Dbref.format(dbref == Dbref.UNKNOWN ? Dbref.NOTHING : dbref);
    }

    private static String isdbref(Invocation mpi, Context ctx, List<String> args) {
        return bool(writtenDbref(args.get(0)).map(mpi.objects()::exists).orElse(false));
    }

    /** The number in text such as {@code #123}, if that is all the text is. */
    private static Optional<Integer> writtenDbref(String text) {
        String trimmed = LegacyText.stripLeading(text);
        if (!trimmed.startsWith("#") || !isNumber(trimmed.substring(1))) {
            return Optional.empty();
        }
        return Optional.of(atoi(trimmed.substring(1)));
    }

    /** An exit's first alias, or any other object's name. */
    private static String name(Invocation mpi, Context ctx, List<String> args) {
        int dbref = require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "NAME");
        String fullName = mpi.objects().name(dbref);
        return mpi.objects().type(dbref) == ObjectType.EXIT ? fullName.split(";", -1)[0] : fullName;
    }

    private static String owner(Invocation mpi, Context ctx, List<String> args) {
        int dbref = matchAny(mpi, ctx, args.get(0));
        if (dbref == Dbref.UNKNOWN) {
            throw mpi.abort(ctx, "OWNER", "Failed match.");
        }
        return reference(mpi.objects(), mpi.objects().owner(dbref));
    }

    /** {controls:object,who}; who defaults to the owner of the code's perms object. */
    private static String controls(Invocation mpi, Context ctx, List<String> args) {
        ObjectStore objects = mpi.objects();
        int dbref = require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "CONTROLS", " (arg1)");
        int who;
        if (args.size() > 1) {
            who = require(mpi, ctx, matchAny(mpi, ctx, args.get(1)), "CONTROLS", " (arg2)");
            if (objects.type(who) != ObjectType.PLAYER) {
                who = objects.owner(who);
            }
        } else {
            who = objects.owner(ctx.perms());
        }
        return bool(mpi.authority().controls(who, dbref));
    }

    private static String dbeq(Invocation mpi, Context ctx, List<String> args) {
        int first = matchAny(mpi, ctx, args.get(0));
        int second = matchAny(mpi, ctx, args.get(1));
        if (first == Dbref.UNKNOWN || second == Dbref.UNKNOWN) {
            throw mpi.abort(ctx, "DBEQ", "Match failed.");
        }
        return bool(first == second);
    }

    private static String typeName(Invocation mpi, Context ctx, String text) {
        int dbref = matchAny(mpi, ctx, text);
        return dbref == Dbref.UNKNOWN ? "Bad" : mpi.objects().type(dbref).displayName();
    }

    /** {contents:object,type}: what the object holds, optionally of one type. */
    private static String contents(Invocation mpi, Context ctx, List<String> args) {
        ObjectStore objects = mpi.objects();
        int dbref = require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "CONTENTS");
        Optional<ObjectType> wanted = wantedType(mpi, ctx, args);
        return objects.contents(dbref).stream()
                .filter(item -> wanted.isEmpty() || objects.type(item) == wanted.get())
                .limit(ListItems.MAX_LIST_LENGTH)
                .map(item -> reference(objects, item))
                .collect(Collectors.joining(ListItems.NEWLINE));
    }

    /** The optional second argument of {contents}; empty means every type. */
    private static Optional<ObjectType> wantedType(Invocation mpi, Context ctx, List<String> args) {
        if (args.size() < 2 || args.get(1).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ObjectType.named(args.get(1)).orElseThrow(() -> mpi.abort(ctx, "CONTENTS",
                "Type must be 'player', 'room', 'thing', 'program', or 'exit'. (arg2).")));
    }

    private static String exits(Invocation mpi, Context ctx, List<String> args) {
        int dbref = require(mpi, ctx, matchAny(mpi, ctx, args.get(0)), "EXITS");
        return mpi.objects().exits(dbref).stream()
                .limit(ListItems.MAX_LIST_LENGTH)
                .map(Dbref::format)
                .collect(Collectors.joining(ListItems.NEWLINE));
    }
}
