package io.github.isinghayush007.jarhound.advisory;

import java.util.Comparator;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** Decides which Maven versions are pre-releases and which line of builds they belong to. */
final class VersionRules {

    // Qualifiers seen in stable real packages: release markers (.Final, .RELEASE, .GA, .SEC),
    // build-line suffixes (guava -jre/-android, postgresql .jre7/-jdbc41), service packs (SP1)
    // and Jetty build dates written as v plus eight digits. Any other letter qualifier counts as
    // a pre-release: recommending one is the worse mistake.
    private static final Set<String> STABLE_QUALIFIERS =
            Set.of("final", "release", "ga", "jre", "android", "sec", "jdbc", "sp", "r");
    private static final Set<String> LINE_QUALIFIERS = Set.of("jre", "android", "jdbc");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z]+[0-9]*|[0-9]+");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Comparator<String> MAVEN_ORDER = (left, right) -> {
        int order = new ComparableVersion(left).compareTo(new ComparableVersion(right));
        return order != 0 ? order : left.compareTo(right);
    };

    private VersionRules() {
    }

    /** Returns true when the version is a pre-release, such as alpha, beta, milestone, rc or snapshot. */
    static boolean isPrerelease(String version) {
        Matcher matcher = TOKEN.matcher(version);
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.isLetter(token.charAt(0)) && !isStableQualifier(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isStableQualifier(String token) {
        String base = letters(token);
        if (STABLE_QUALIFIERS.contains(base)) {
            return true;
        }
        String digits = token.substring(base.length());
        return "v".equals(base) && digits.length() == 8;
    }

    /** Returns the build-line qualifier, or an empty string for the default line (.Final, .RELEASE, .GA or none). */
    static String buildLine(String version) {
        Matcher matcher = TOKEN.matcher(version);
        Set<String> line = new TreeSet<>();
        if (isDateVersion(version)) {
            line.add("date");
        }
        while (matcher.find()) {
            String token = matcher.group().toLowerCase(Locale.ROOT);
            if (Character.isLetter(token.charAt(0)) && LINE_QUALIFIERS.contains(letters(token))) {
                line.add(token);
            }
        }
        return String.join("+", line);
    }

    /** Returns true when the first numeric segment has eight digits, as in Apache Commons date versions. */
    static boolean isDateVersion(String version) {
        Matcher matcher = DIGITS.matcher(version);
        return matcher.find() && matcher.group().length() == 8;
    }

    /** Compares two versions in Maven's order. */
    static int compare(String left, String right) {
        return MAVEN_ORDER.compare(left, right);
    }

    /** Returns Maven's version order, from oldest to newest. */
    static Comparator<String> mavenOrder() {
        return MAVEN_ORDER;
    }

    /** Returns true when the first number differs between the two versions. */
    static boolean majorChange(String version, String safeVersion) {
        return !firstNumber(version).equals(firstNumber(safeVersion));
    }

    private static String firstNumber(String version) {
        Matcher matcher = DIGITS.matcher(version);
        if (!matcher.find()) {
            return "";
        }
        String stripped = matcher.group().replaceFirst("^0+", "");
        return stripped.isEmpty() ? "0" : stripped;
    }

    private static String letters(String token) {
        int end = token.length();
        while (end > 0 && Character.isDigit(token.charAt(end - 1))) {
            end--;
        }
        return token.substring(0, end).toLowerCase(Locale.ROOT);
    }
}
