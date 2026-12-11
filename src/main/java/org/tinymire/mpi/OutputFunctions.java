package org.tinymire.mpi;

import static org.tinymire.mpi.ObjectAccess.matchAny;
import static org.tinymire.mpi.ObjectAccess.matchWritable;
import static org.tinymire.mpi.ObjectAccess.require;

import java.util.List;
import java.util.Map;

/** Messages to players and rooms, and the server's name and version. */
final class OutputFunctions {
    static final String MUCK_NAME = "TinyMIRE";
    static final String VERSION = "TinyMIRE MPI (port of Tapestries legacy MPI)";
    private static final int MAX_SPEAKER_NAME = 16;

    private OutputFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("TELL", OutputFunctions::tell);
        into.put("OTELL", OutputFunctions::otell);
        into.put("MUCKNAME", (mpi, ctx, args) -> MUCK_NAME);
        into.put("VERSION", (mpi, ctx, args) -> VERSION);
    }

    /** {tell:message,who}: sends each line; returns the message. */
    private static String tell(Invocation mpi, Context ctx, List<String> args) {
        int target = args.size() > 1 ? matchWritable(mpi, ctx, args.get(1)) : ctx.player();
        require(mpi, ctx, target, "TELL");
        ObjectStore objects = mpi.objects();
        boolean isToSomeoneElse = target != objects.owner(ctx.perms()) && target != ctx.player();
        String prefix = (isToSomeoneElse ? "> " : "") + speakerPrefix(mpi, ctx, target, args.get(0));
        for (String line : ListItems.split(args.get(0), ListItems.NEWLINE)) {
            mpi.notify(target, prefix + line);
        }
        return args.get(0);
    }

    /** {otell:message,room,excluded}: sends each line to everyone in the room but one. */
    private static String otell(Invocation mpi, Context ctx, List<String> args) {
        ObjectStore objects = mpi.objects();
        int room = args.size() > 1 ? matchWritable(mpi, ctx, args.get(1)) : objects.location(ctx.player());
        require(mpi, ctx, room, "OTELL");
        int excluded = args.size() > 2 ? matchAny(mpi, ctx, args.get(2)) : ctx.player();
        String prefix = speakerPrefix(mpi, ctx, Dbref.NOTHING, args.get(0));
        for (String line : ListItems.split(args.get(0), ListItems.NEWLINE)) {
            for (int listener : objects.contents(room)) {
                if (listener != excluded) {
                    mpi.notify(listener, prefix + line);
                }
            }
        }
        return args.get(0);
    }

    /**
     * The player's name to put in front of the message, if the policy requires one: a
     * space follows unless the message starts with an apostrophe or whitespace.
     */
    private static String speakerPrefix(Invocation mpi, Context ctx, int target, String message) {
        if (!mpi.permissions().mustNameSpeaker(ctx.player(), ctx.trigger(), target, message)) {
            return "";
        }
        String speaker = mpi.objects().name(ctx.player());
        boolean startsWithGap = !message.isEmpty() && Character.isWhitespace(message.charAt(0));
        boolean needsGap = !message.startsWith("'") && !startsWithGap;
        String shortName = speaker.substring(0, Math.min(speaker.length(), MAX_SPEAKER_NAME));
        return shortName + (needsGap ? " " : "");
    }
}
