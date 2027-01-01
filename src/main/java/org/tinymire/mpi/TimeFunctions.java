package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.atol;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Time conversions use the engine clock's zone as the server's local zone. */
final class TimeFunctions {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US);
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/yy", Locale.US);
    private static final Pattern LEGACY_DATE = Pattern.compile(
            "\\s*([+-]?\\d++):\\s*([+-]?\\d++):\\s*([+-]?\\d++)\\s*"
            + "([+-]?\\d++)/\\s*([+-]?\\d++)/\\s*([+-]?\\d++)");
    private static final int SECONDS_PER_HOUR = 3600;

    private TimeFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("SECS", (mpi, ctx, args) -> String.valueOf(mpi.now().toEpochSecond()));
        into.put("TIME", (mpi, ctx, args) -> localTime(mpi, args).format(TIME_FORMAT));
        into.put("DATE", (mpi, ctx, args) -> localTime(mpi, args).format(DATE_FORMAT));
        into.put("TZOFFSET", TimeFunctions::tzoffset);
        into.put("FTIME", TimeFunctions::ftime);
        into.put("CONVSECS", TimeFunctions::convsecs);
        into.put("CONVTIME", TimeFunctions::convtime);
        into.put("TIMESTR", (mpi, ctx, args) -> timestr(atoi(args.getFirst())));
        into.put("LTIMESTR", (mpi, ctx, args) -> longDuration(atoi(args.getFirst())));
        into.put("STIMESTR", (mpi, ctx, args) -> shortDuration(atoi(args.getFirst())));
    }

    private static ZonedDateTime localTime(Invocation mpi, List<String> args) {
        ZonedDateTime now = mpi.now();
        return args.isEmpty() ? now : now.plusSeconds((long) SECONDS_PER_HOUR * atoi(args.get(0)));
    }

    private static String tzoffset(Invocation mpi, Context ctx, List<String> args) {
        if (args.isEmpty()) return String.valueOf(mpi.now().getOffset().getTotalSeconds());
        try {
            ZoneId zone = ZoneId.of(args.getFirst().strip());
            Instant instant = args.size() > 1
                    ? Instant.ofEpochSecond(Long.parseLong(args.get(1).strip()))
                    : mpi.now().toInstant();
            return String.valueOf(zone.getRules().getOffset(instant).getTotalSeconds());
        } catch (DateTimeException | NumberFormatException e) {
            throw mpi.abort(ctx, "TZOFFSET", "Invalid timezone or timestamp.");
        }
    }

    private static String ftime(Invocation mpi, Context ctx, List<String> args) {
        ZonedDateTime now = mpi.now();
        try {
            Instant instant = args.size() > 2 ? Instant.ofEpochSecond(atol(args.get(2))) : now.toInstant();
            ZoneId zone = now.getZone();
            if (args.size() > 1) {
                long offset = atol(args.get(1));
                if (offset < -64800 || offset > 64800) {
                    throw mpi.abort(ctx, "FTIME", "Time or timezone offset is out of range.");
                }
                zone = ZoneId.ofOffset("GMT", ZoneOffset.ofTotalSeconds((int) offset));
            }
            ZonedDateTime time = instant.atZone(zone);
            String format = args.getFirst();
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < format.length(); i++) {
                char ch = format.charAt(i);
                if (ch == '%' && i + 1 < format.length()) {
                    result.append(formatPart(time, format.charAt(++i)));
                } else {
                    result.append(ch);
                }
                if (result.length() >= LegacyText.BUFFER_LEN) {
                    throw mpi.abort(ctx, "FTIME", "Output limit exceeded.");
                }
            }
            return mpi.boundedResult(result.toString(), ctx);
        } catch (DateTimeException | ArithmeticException e) {
            throw mpi.abort(ctx, "FTIME", "Time or timezone offset is out of range.");
        }
    }

    private static String formatPart(ZonedDateTime time, char code) {
        return switch (code) {
            case 'a' -> format(time, "EEE");
            case 'A' -> format(time, "EEEE");
            case 'b', 'h' -> format(time, "MMM");
            case 'B' -> format(time, "MMMM");
            case 'c' -> time.format(DATE_FORMAT) + " " + time.format(TIME_FORMAT);
            case 'C' -> format(time, "EEEE MMMM ") + space(time.getDayOfMonth()) + ", " + format(time, "uuuu");
            case 'd' -> number(time.getDayOfMonth(), 2);
            case 'D', 'x' -> time.format(DATE_FORMAT);
            case 'e' -> space(time.getDayOfMonth());
            case 'H' -> number(time.getHour(), 2);
            case 'I' -> number(hour12(time), 2);
            case 'j' -> number(time.getDayOfYear(), 3);
            case 'k' -> space(time.getHour());
            case 'l' -> space(hour12(time));
            case 'm' -> number(time.getMonthValue(), 2);
            case 'M' -> number(time.getMinute(), 2);
            case 'p' -> time.getHour() < 12 ? "AM" : "PM";
            case 'r' -> number(hour12(time), 2) + ":" + number(time.getMinute(), 2)
                    + ":" + number(time.getSecond(), 2) + (time.getHour() < 12 ? " AM" : " PM");
            case 'R' -> format(time, "HH:mm");
            case 'S' -> number(time.getSecond(), 2);
            case 'T', 'X' -> time.format(TIME_FORMAT);
            case 'U' -> number(week(time, false), 2);
            case 'w' -> String.valueOf(time.getDayOfWeek().getValue() % 7);
            case 'W' -> number(week(time, true), 2);
            case 'y' -> format(time, "yy");
            case 'Y' -> format(time, "uuuu");
            case 'Z' -> format(time, "z");
            case '%' -> "%";
            default -> "%" + code;
        };
    }

    private static String format(ZonedDateTime time, String pattern) {
        return time.format(DateTimeFormatter.ofPattern(pattern, Locale.US));
    }

    private static String number(int value, int width) {
        return String.format(Locale.ROOT, "%0" + width + "d", value);
    }

    private static String space(int value) {
        return value < 10 ? " " + value : String.valueOf(value);
    }

    private static int hour12(ZonedDateTime time) {
        return (time.getHour() + 11) % 12 + 1;
    }

    private static int week(ZonedDateTime time, boolean mondayFirst) {
        int weekday = mondayFirst ? time.getDayOfWeek().getValue() - 1 : time.getDayOfWeek().getValue() % 7;
        return (time.getDayOfYear() - 1 + 7 - weekday) / 7;
    }

    private static String convsecs(Invocation mpi, Context ctx, List<String> args) {
        try {
            ZonedDateTime time = Instant.ofEpochSecond(atol(args.getFirst())).atZone(mpi.now().getZone());
            return format(time, "EEE MMM ") + space(time.getDayOfMonth()) + " "
                    + time.format(TIME_FORMAT) + " " + format(time, "uuuu");
        } catch (DateTimeException | ArithmeticException e) {
            throw mpi.abort(ctx, "CONVSECS", "Time is out of range.");
        }
    }

    private static String convtime(Invocation mpi, Context ctx, List<String> args) {
        Matcher match = LEGACY_DATE.matcher(args.getFirst());
        if (!match.lookingAt()) throw mpi.abort(ctx, "CONVTIME", "Needs HH:MM:SS MO/DY/YR time string format.");
        int[] values = new int[6];
        try {
            for (int i = 0; i < values.length; i++) values[i] = Integer.parseInt(match.group(i + 1));
        } catch (NumberFormatException e) {
            throw mpi.abort(ctx, "CONVTIME", "Date or time field is out of range.");
        }
        int hour = values[0], minute = values[1], second = values[2];
        int month = values[3], day = values[4], year = values[5];
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59
                || month < 1 || month > 12 || day < 1 || day > 31 || year < 0 || year > 99) {
            throw mpi.abort(ctx, "CONVTIME", "Date or time field is out of range.");
        }
        int fullYear = year >= 70 ? 1900 + year : 2000 + year;
        return String.valueOf(LocalDate.of(fullYear, month, 1).plusDays(day - 1)
                .atTime(hour, minute, second).atZone(mpi.now().getZone()).toEpochSecond());
    }

    private static String timestr(int seconds) {
        int days = seconds >= 86400 ? seconds / 86400 : 0;
        int remainder = days > 0 ? seconds % 86400 : seconds;
        int hours = remainder >= 3600 ? remainder / 3600 : 0;
        if (hours > 0) remainder %= 3600;
        int minutes = remainder >= 60 ? remainder / 60 : 0;
        return (days > 0 ? days + "d " : "") + number(hours, 2) + ":" + number(minutes, 2);
    }

    private static String shortDuration(int seconds) {
        if (seconds >= 86400) return seconds / 86400 + "d";
        if (seconds >= 3600) return seconds / 3600 + "h";
        if (seconds >= 60) return seconds / 60 + "m";
        return seconds + "s";
    }

    private static String longDuration(int seconds) {
        List<String> parts = new ArrayList<>();
        int[] units = {604800, 86400, 3600, 60};
        String[] names = {"week", "day", "hour", "min"};
        for (int i = 0; i < units.length; i++) {
            if (seconds >= units[i]) {
                int amount = seconds / units[i];
                parts.add(amount + " " + names[i] + (amount == 1 ? "" : "s"));
                seconds %= units[i];
            }
        }
        if (seconds != 0 || parts.isEmpty()) parts.add(seconds + " sec" + (seconds == 1 ? "" : "s"));
        return String.join(", ", parts);
    }
}
