package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.advisory.OsvClient.Affected;
import io.github.isinghayush007.jarhound.advisory.OsvClient.Event;
import io.github.isinghayush007.jarhound.advisory.OsvClient.Range;
import java.util.List;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** Finds the fixed version of the OSV range that contains a requested Maven version. */
final class VersionRanges {

    private VersionRanges() {
    }

    /** Returns the fixed version of the matching range containing the asked version, or null when there is none. */
    static String fixedIn(List<Affected> affected, String packageName, String askedVersion) {
        if (affected == null) {
            return null;
        }
        for (Affected entry : affected) {
            if (entry == null || entry.packageInfo() == null || entry.ranges() == null) {
                continue;
            }
            if (!"Maven".equalsIgnoreCase(entry.packageInfo().ecosystem())
                    || !packageName.equals(entry.packageInfo().name())) {
                continue;
            }
            for (Range range : entry.ranges()) {
                if (range == null || range.events() == null) {
                    continue;
                }
                if (range.type() != null && !"ECOSYSTEM".equalsIgnoreCase(range.type())) {
                    continue;
                }
                String fixed = fixedInRange(range.events(), askedVersion);
                if (fixed != null) {
                    return fixed;
                }
            }
        }
        return null;
    }

    // Walks the range's events and returns the fixed version when an interval containing the asked
    // version closes with a fixed event; last_affected and limit intervals have no fix.
    private static String fixedInRange(List<Event> events, String askedVersion) {
        String introduced = null;
        for (Event event : events) {
            if (event == null) {
                continue;
            }
            if (event.introduced() != null) {
                introduced = event.introduced();
            } else if (event.fixed() != null) {
                if (contains(askedVersion, introduced, event.fixed(), false)) {
                    return event.fixed();
                }
                introduced = null;
            } else if (event.lastAffected() != null) {
                introduced = null;
            } else if (event.limit() != null) {
                introduced = null;
            }
        }
        return null;
    }

    private static boolean contains(String asked, String introduced, String end, boolean endInclusive) {
        ComparableVersion askedVersion = new ComparableVersion(asked);
        if (introduced != null && !"0".equals(introduced)
                && askedVersion.compareTo(new ComparableVersion(introduced)) < 0) {
            return false;
        }
        int toEnd = askedVersion.compareTo(new ComparableVersion(end));
        return endInclusive ? toEnd <= 0 : toEnd < 0;
    }
}
