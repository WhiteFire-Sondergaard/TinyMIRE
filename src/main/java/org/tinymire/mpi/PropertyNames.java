package org.tinymire.mpi;

/** Legacy property-name rules. */
final class PropertyNames {
    private PropertyNames() {
    }

    /** Leading slashes don't change which property a name refers to. */
    static String withoutLeadingSlashes(String name) {
        int start = 0;
        while (start < name.length() && name.charAt(start) == '/') {
            start++;
        }
        return name.substring(start);
    }
}
