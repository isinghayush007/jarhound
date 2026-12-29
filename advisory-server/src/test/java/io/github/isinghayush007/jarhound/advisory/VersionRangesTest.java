package io.github.isinghayush007.jarhound.advisory;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.advisory.OsvClient.Affected;
import io.github.isinghayush007.jarhound.advisory.OsvClient.Event;
import io.github.isinghayush007.jarhound.advisory.OsvClient.PackageInfo;
import io.github.isinghayush007.jarhound.advisory.OsvClient.Range;
import java.util.List;
import org.junit.jupiter.api.Test;

class VersionRangesTest {

    private static final String PACKAGE = "org.example:demo";

    @Test
    void comparesVersionsWithMavenRules() {
        List<Affected> affected = List.of(affected(PACKAGE, range(introduced("2.0"), fixed("2.10"))));

        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "2.9")).isEqualTo("2.10");
        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "2.10")).isNull();
        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "1.9")).isNull();
    }

    @Test
    void returnsNullForARangeEndingWithLastAffected() {
        List<Affected> affected = List.of(affected(
                PACKAGE,
                range(introduced("1.0"), lastAffected("1.4")),
                range(introduced("2.0"), fixed("2.5"))));

        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "1.2")).isNull();
        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "2.1")).isEqualTo("2.5");
    }

    @Test
    void ignoresOtherPackagesAndNonEcosystemRanges() {
        List<Affected> affected = List.of(
                affected("org.example:other", range(introduced("0"), fixed("9.9.9"))),
                new Affected(
                        new PackageInfo("Maven", PACKAGE),
                        List.of(
                                new Range("GIT", List.of(introduced("0"), fixed("8.8.8"))),
                                range(introduced("1.0"), fixed("1.2.3"))),
                        null));

        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "1.1")).isEqualTo("1.2.3");
    }

    @Test
    void affectsMatchesRangesVersionListsAndExcludesOtherPackages() {
        List<Affected> affected = List.of(
                affected(PACKAGE, range(introduced("1.0"), fixed("1.5"))),
                affected(PACKAGE, range(introduced("2.0"), lastAffected("2.4"))),
                new Affected(new PackageInfo("Maven", PACKAGE), null, List.of("3.0")),
                affected("org.example:other", range(introduced("0"), fixed("9.0"))));
        assertThat(VersionRanges.affects(affected, PACKAGE, "2.5")).isFalse();

        assertThat(VersionRanges.affects(affected, PACKAGE, "0.9")).isFalse();
        assertThat(VersionRanges.affects(affected, PACKAGE, "1.0")).isTrue();
        assertThat(VersionRanges.affects(affected, PACKAGE, "1.4.9")).isTrue();
        assertThat(VersionRanges.affects(affected, PACKAGE, "1.5")).isFalse();
        assertThat(VersionRanges.affects(affected, PACKAGE, "2.4")).isTrue();
        assertThat(VersionRanges.affects(affected, PACKAGE, "3.0")).isTrue();
        assertThat(VersionRanges.affects(affected, "org.example:other", "1.0")).isTrue();
        assertThat(VersionRanges.affects(null, PACKAGE, "1.0")).isFalse();
    }

    @Test
    void affectsTreatsIntroducedWithoutClosingEventAsOpenEnded() {
        List<Affected> affected = List.of(affected(PACKAGE, range(introduced("2.0"))));

        assertThat(VersionRanges.affects(affected, PACKAGE, "1.9")).isFalse();
        assertThat(VersionRanges.affects(affected, PACKAGE, "2.0")).isTrue();
        assertThat(VersionRanges.affects(affected, PACKAGE, "9.9")).isTrue();
    }

    @Test
    void handlesUnboundedIntroducedAndMissingRanges() {
        List<Affected> affected = List.of(
                new Affected(new PackageInfo("Maven", PACKAGE), null, null),
                affected(PACKAGE, range(introduced("0"), fixed("2.0"))));

        assertThat(VersionRanges.fixedIn(affected, PACKAGE, "0.1")).isEqualTo("2.0");
        assertThat(VersionRanges.fixedIn(null, PACKAGE, "1.0")).isNull();
    }

    private static Affected affected(String packageName, Range... ranges) {
        return new Affected(new PackageInfo("Maven", packageName), List.of(ranges), null);
    }

    private static Range range(Event... events) {
        return new Range("ECOSYSTEM", List.of(events));
    }

    private static Event introduced(String version) {
        return new Event(version, null, null, null);
    }

    private static Event fixed(String version) {
        return new Event(null, version, null, null);
    }

    private static Event lastAffected(String version) {
        return new Event(null, null, version, null);
    }
}
