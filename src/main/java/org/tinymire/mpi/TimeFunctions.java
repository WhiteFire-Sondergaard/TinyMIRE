package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.atoi;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** The current time. "Local" means the time zone of the engine's clock. */
final class TimeFunctions {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/yy");
    private static final int SECONDS_PER_HOUR = 3600;

    private TimeFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("SECS", (mpi, ctx, args) -> String.valueOf(mpi.now().toEpochSecond()));
        into.put("TIME", (mpi, ctx, args) -> localTime(mpi, args).format(TIME_FORMAT));
        into.put("DATE", (mpi, ctx, args) -> localTime(mpi, args).format(DATE_FORMAT));
    }

    /**
     * mfn_time/mfn_date: local time, shifted by a number of hours if one is given.
     * With an offset, the C also adds the server's tz setting; that isn't modelled.
     */
    private static ZonedDateTime localTime(Invocation mpi, List<String> args) {
        ZonedDateTime now = mpi.now();
        return args.isEmpty() ? now : now.plusSeconds((long) SECONDS_PER_HOUR * atoi(args.get(0)));
    }
}
