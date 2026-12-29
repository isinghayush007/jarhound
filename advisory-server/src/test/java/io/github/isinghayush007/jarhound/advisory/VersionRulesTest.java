package io.github.isinghayush007.jarhound.advisory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VersionRulesTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "alpha1",
                "beta-3",
                "M5",
                "m3",
                "RC1",
                "CR2",
                "pr3",
                "b01",
                "SNAPSHOT",
                "Alpha2",
                "ea",
                "2.0-alpha1",
                "3.0.0-beta3",
                "7.1.0-RC1",
                "1.0-unknown",
                "1.0-v2020061"
            })
    void treatsPrereleaseQualifiersAndUnknownQualifiersAsPrerelease(String version) {
        assertThat(VersionRules.isPrerelease(version)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "4.1.50.Final",
                "5.2.3.RELEASE",
                "31.1-jre",
                "33.7.2-android",
                "42.2.5.jre7",
                "r09",
                "2.5.6.SEC03",
                "9.4-1201-jdbc41",
                "20261213",
                "5.3.17",
                "2.26.1",
                "3.0.0.GA",
                "9.4.30.v20200611",
                "1.0.SP1",
                "2.5.6.SP2"
            })
    void treatsKnownReleaseQualifiersAndNumbersAsStable(String version) {
        assertThat(VersionRules.isPrerelease(version)).isFalse();
    }

    @Test
    void groupsVersionsIntoTheSameLineOfBuilds() {
        assertThat(VersionRules.buildLine("4.1.50.Final")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("5.2.3.RELEASE")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("3.0.0.GA")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("20261213")).isNotEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("31.1-jre")).isEqualTo(VersionRules.buildLine("33.7.2-jre"));
        assertThat(VersionRules.buildLine("31.1-jre")).isNotEqualTo(VersionRules.buildLine("33.7.2-android"));
        assertThat(VersionRules.buildLine("42.2.5.jre7")).isEqualTo(VersionRules.buildLine("42.2.28.jre7"));
        assertThat(VersionRules.buildLine("42.2.5.jre7")).isNotEqualTo(VersionRules.buildLine("42.2.5.jre6"));
        assertThat(VersionRules.buildLine("42.2.5.jre7")).isNotEqualTo(VersionRules.buildLine("42.2.28"));
        assertThat(VersionRules.buildLine("2.5.6.SEC03")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("2.5.6.SEC03")).isEqualTo(VersionRules.buildLine("2.5.6"));
        assertThat(VersionRules.buildLine("2.5.6.SEC03")).isEqualTo(VersionRules.buildLine("2.5.7.RELEASE"));
        assertThat(VersionRules.buildLine("9.4.30.v20200611")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("1.0.SP1")).isEqualTo(VersionRules.buildLine("5.3.17"));
        assertThat(VersionRules.buildLine("2.5.6.SP2")).isEqualTo(VersionRules.buildLine("2.5.6"));
        assertThat(VersionRules.buildLine("9.4-1201-jdbc41")).isEqualTo(VersionRules.buildLine("9.4-1202-jdbc41"));
        assertThat(VersionRules.buildLine("9.4-1201-jdbc41")).isNotEqualTo(VersionRules.buildLine("9.4-1202-jdbc42"));
        assertThat(VersionRules.buildLine("9.4-1201-jdbc41")).isNotEqualTo(VersionRules.buildLine("9.4.1207"));
        assertThat(VersionRules.buildLine("r09")).isEqualTo(VersionRules.buildLine("31.1"));
        assertThat(VersionRules.buildLine("r09")).isNotEqualTo(VersionRules.buildLine("33.7.2-jre"));
        assertThat(VersionRules.buildLine("33.7.2-jre")).isEqualTo(VersionRules.buildLine("33.7.0-rc1-jre"));
    }

    @Test
    void treatsDateVersionsAsTheirOwnLine() {
        assertThat(VersionRules.isDateVersion("20030203.000550")).isTrue();
        assertThat(VersionRules.isDateVersion("20261213")).isTrue();
        assertThat(VersionRules.isDateVersion("2.6")).isFalse();
        assertThat(VersionRules.buildLine("20030203.000550")).isEqualTo(VersionRules.buildLine("20261213"));
        assertThat(VersionRules.buildLine("20261213")).isEqualTo("date");
        assertThat(VersionRules.buildLine("20261213-jre")).isEqualTo("date+jre");
    }

    @Test
    void ordersVersionsUsingMavenComparableVersion() {
        assertThat(VersionRules.compare("2.10.0", "2.9.1")).isPositive();
        assertThat(VersionRules.compare("3.0.0-beta3", "2.26.1")).isPositive();
        assertThat(VersionRules.compare("2.25.4", "2.25.5")).isNegative();
        assertThat(List.of("33.8.0-android", "33.8.0-jre", "31.1-jre").stream()
                        .sorted(VersionRules.mavenOrder())
                        .toList())
                .containsExactly("31.1-jre", "33.8.0-android", "33.8.0-jre");
    }

    @Test
    void reportsMajorChangeOnlyWhenFirstNumberDiffers() {
        assertThat(VersionRules.majorChange("5.3.17", "6.2.19")).isTrue();
        assertThat(VersionRules.majorChange("31.1-jre", "33.7.2-jre")).isTrue();
        assertThat(VersionRules.majorChange("2.14.1", "2.25.4")).isFalse();
        assertThat(VersionRules.majorChange("1.0-beta1", "1.0")).isFalse();
    }
}
