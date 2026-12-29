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

    /** Returns true when the advisory lists this package and the asked version in one of its affected entries. */
    static boolean affects(List<Affected> affected, String packageName, String askedVersion) {
        if (affected == null) {
            return false;
        }
        for (Affected entry : affected) {
            if (entry == null || entry.packageInfo() == null) {
                continue;
            }
            if (!"Maven".equalsIgnoreCase(entry.packageInfo().ecosystem())
                    || !packageName.equals(entry.packageInfo().name())) {
                continue;
            }
            if (entry.versions() != null && entry.versions().contains(askedVersion)) {
                return true;
            }
            if (entry.ranges() == null) {
                continue;
            }
            for (Range range : entry.ranges()) {
                if (range == null || range.events() == null) {
                    continue;
                }
                if (range.type() != null && !"ECOSYSTEM".equalsIgnoreCase(range.type())) {
                    continue;
                }
                if (affectsRange(range.events(), askedVersion)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Walks the range's events and returns true when the asked version falls in an interval
    // that starts with introduced and ends with fixed, last_affected or limit, or stays open.
    private static boolean affectsRange(List<Event> events, String askedVersion) {
        String introduced = null;
        boolean open = false;
        for (Event event : events) {
            if (event == null) {
                continue;
            }
            if (event.introduced() != null) {
                introduced = event.introduced();
                open = true;
            } else if (event.fixed() != null) {
                if (open && contains(askedVersion, introduced, event.fixed())) {
                    return true;
                }
                introduced = null;
                open = false;
            } else if (event.lastAffected() != null) {
                if (open && upTo(askedVersion, introduced, event.lastAffected())) {
                    return true;
                }
                introduced = null;
                open = false;
            } else if (event.limit() != null) {
                if (open && contains(askedVersion, introduced, event.limit())) {
                    return true;
                }
                introduced = null;
                open = false;
            }
        }
        return open && atOrAbove(askedVersion, introduced);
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
                if (contains(askedVersion, introduced, event.fixed())) {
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

    private static boolean contains(String asked, String introduced, String end) {
        return atOrAbove(asked, introduced)
                && new ComparableVersion(asked).compareTo(new ComparableVersion(end)) < 0;
    }

    private static boolean upTo(String asked, String introduced, String end) {
        return atOrAbove(asked, introduced)
                && new ComparableVersion(asked).compareTo(new ComparableVersion(end)) <= 0;
    }

    private static boolean atOrAbove(String asked, String introduced) {
        if (introduced == null || "0".equals(introduced)) {
            return true;
        }
        return new ComparableVersion(asked).compareTo(new ComparableVersion(introduced)) >= 0;
    }
}
