package io.github.isinghayush007.jarhound.advisory;

/** Validates the package and version arguments shared by the advisory tools. */
final class ToolInput {

    private ToolInput() {
    }

    static void requirePackage(String value) {
        String[] parts = value == null ? new String[0] : value.split(":", -1);
        if (parts.length != 2 || !validCoordinatePart(parts[0]) || !validCoordinatePart(parts[1])) {
            throw new IllegalArgumentException("Invalid package: use group:artifact with letters, digits, '.', '_' or '-', "
                    + "for example org.apache.logging.log4j:log4j-core.");
        }
    }

    static void requireVersion(String value) {
        if (value == null || value.contains("..") || !value.matches("[A-Za-z0-9][A-Za-z0-9._+~-]*")) {
            throw new IllegalArgumentException("Invalid version: use a single version without spaces, slashes or control "
                    + "characters, for example 2.14.1.");
        }
    }

    private static boolean validCoordinatePart(String part) {
        return !part.isEmpty()
                && !part.contains("..")
                && part.matches("[A-Za-z0-9][A-Za-z0-9._-]*");
    }
}
