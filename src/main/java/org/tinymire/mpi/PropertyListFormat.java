package org.tinymire.mpi;

/** Naming conventions for legacy numbered property lists, in priority order. */
public final class PropertyListFormat {
    private PropertyListFormat() { }

    public static String path(String base, int format, int position) {
        return switch (format) {
            case 0 -> base + "#/" + position;
            case 1 -> base + "/" + position;
            case 2 -> base + position;
            default -> throw new IllegalArgumentException("Invalid property list format.");
        };
    }

    /** Returns the matching format, or -1 for a path that is not a canonical integer item. */
    public static int format(String base, String path) {
        for (int format = 0; format < 3; format++) {
            String prefix = switch (format) {
                case 0 -> base + "#/";
                case 1 -> base + "/";
                default -> base;
            };
            if (!path.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
            String suffix = path.substring(prefix.length());
            try {
                int position = Integer.parseInt(suffix);
                if (Integer.toString(position).equals(suffix)) return format;
            } catch (NumberFormatException ignored) {
                // This path is not a numbered item in this format.
            }
        }
        return -1;
    }
}
