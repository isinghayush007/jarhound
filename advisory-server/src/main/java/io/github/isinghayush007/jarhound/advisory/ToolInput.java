package io.github.isinghayush007.jarhound.advisory;

import java.util.Locale;
import java.util.regex.Pattern;

/** Validates the package, version and advisory id arguments and URI parts shared by the advisory server. */
final class ToolInput {

    private static final int MAX_PART_LENGTH = 256;
    private static final int MAX_ID_LENGTH = 64;
    private static final Pattern PACKAGE_PART = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+~-]*");
    private static final Pattern ADVISORY_ID = Pattern.compile("[A-Z][A-Z0-9]*-[a-z0-9._-]+");

    private ToolInput() {
    }

    static void requirePackage(String value) {
        if (value == null || value.length() > MAX_PART_LENGTH * 2 + 1) {
            throw invalidPackage();
        }
        String[] parts = value.split(":", -1);
        if (parts.length != 2 || !validCoordinatePart(parts[0]) || !validCoordinatePart(parts[1])) {
            throw invalidPackage();
        }
    }

    static void requireVersion(String value) {
        if (value == null
                || value.length() > MAX_PART_LENGTH
                || value.contains("..")
                || !VERSION.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid version: use a single version without spaces, slashes or control "
                    + "characters, for example 2.14.1.");
        }
    }

    /** Checks an advisory id in the one canonical spelling OSV.dev uses: upper-case prefix, lower-case suffix. */
    static void requireAdvisoryId(String value) {
        if (value == null || value.length() > MAX_ID_LENGTH || !ADVISORY_ID.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid advisory id: use the id as OSV.dev writes it, an upper-case "
                    + "prefix and a lower-case suffix, for example GHSA-jfh8-c2jp-5v3q or CVE-2021-44228.");
        }
    }

    /** Canonical Maven coordinates use a lower-case group and artifact; an upper-case spelling is refused. */
    static void requireCanonicalPackage(String group, String artifact) {
        if (group == null || artifact == null) {
            throw invalidPackage();
        }
        requirePackage(group + ":" + artifact);
        if (!group.equals(group.toLowerCase(Locale.ROOT))
                || !artifact.equals(artifact.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Invalid package: use the lower-case group and artifact, for example "
                    + "org.apache.logging.log4j:log4j-core.");
        }
    }

    private static IllegalArgumentException invalidPackage() {
        return new IllegalArgumentException("Invalid package: use group:artifact with letters, digits, '.', '_' or '-', "
                + "for example org.apache.logging.log4j:log4j-core.");
    }

    private static boolean validCoordinatePart(String part) {
        return !part.isEmpty()
                && part.length() <= MAX_PART_LENGTH
                && !part.contains("..")
                && PACKAGE_PART.matcher(part).matches();
    }
}
