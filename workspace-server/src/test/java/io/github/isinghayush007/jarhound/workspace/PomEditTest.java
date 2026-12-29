package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class PomEditTest {

    private static final String JACKSON = "com.fasterxml.jackson.core:jackson-databind";
    private static final String LOG4J = "org.apache.logging.log4j:log4j-core";

    @Test
    void changesDirectVersionWithCrlfTabsCommentsExclusionsAndPluginDependency() throws Exception {
        String pom = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\r\n"
                + "\t<modelVersion>4.0.0</modelVersion>\r\n"
                + "\t<groupId>com.example</groupId>\r\n"
                + "\t<artifactId>svc</artifactId>\r\n"
                + "\t<version>1.0.0</version>\r\n"
                + "\t<!-- fake <dependency><groupId>com.fasterxml.jackson.core</groupId>"
                + "<artifactId>jackson-databind</artifactId><version>2.9.10</version></dependency> -->\r\n"
                + "\t<dependencies>\r\n"
                + "\t\t<dependency>\r\n"
                + "\t\t\t<groupId>com.fasterxml.jackson.core</groupId>\r\n"
                + "\t\t\t<artifactId>jackson-databind</artifactId>\r\n"
                + "\t\t\t<version>2.9.10</version>\r\n"
                + "\t\t\t<exclusions>\r\n"
                + "\t\t\t\t<exclusion>\r\n"
                + "\t\t\t\t\t<groupId>com.fasterxml.jackson.core</groupId>\r\n"
                + "\t\t\t\t\t<artifactId>jackson-databind</artifactId>\r\n"
                + "\t\t\t\t</exclusion>\r\n"
                + "\t\t\t</exclusions>\r\n"
                + "\t\t</dependency>\r\n"
                + "\t</dependencies>\r\n"
                + "\t<build><plugins><plugin><artifactId>x</artifactId><dependencies><dependency>\r\n"
                + "\t\t<groupId>com.fasterxml.jackson.core</groupId>\r\n"
                + "\t\t<artifactId>jackson-databind</artifactId>\r\n"
                + "\t\t<version>2.9.10</version>\r\n"
                + "\t</dependency></dependencies></plugin></plugins></build>\r\n"
                + "</project>\r\n";
        String expected = pom.replaceFirst(
                "(\t\t\t<version>)2\\.9\\.10(</version>)", "$1" + "2.25.4" + "$2");

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependency");
        assertThat(result.alsoChanges()).isEmpty();
        assertThat(result.text()).isEqualTo(expected);
        assertThat(result.text()).contains("2.9.10</version>\r\n\t</dependency></dependencies></plugin>");
        assertThat(result.text()).contains("<!-- fake <dependency><groupId>com.fasterxml.jackson.core</groupId>");
        assertThat(result.text().replace("\r\n", "")).doesNotContain("\n").doesNotContain("\r");
    }

    @Test
    void changesPropertyAndListsOtherPackagesUsingIt() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <jackson.version>2.9.10</jackson.version>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                      <version>${jackson.version}</version>
                    </dependency>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-core</artifactId>
                      <version>${jackson.version}</version>
                    </dependency>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-annotations</artifactId>
                      <version>${jackson.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """;

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("property");
        assertThat(result.alsoChanges())
                .containsExactly(
                        "com.fasterxml.jackson.core:jackson-core",
                        "com.fasterxml.jackson.core:jackson-annotations");
        assertThat(result.text()).isEqualTo(pom.replace("<jackson.version>2.9.10", "<jackson.version>2.25.4"));
    }

    @Test
    void changesExplicitVersionInDependencyManagement() throws Exception {
        String pom = pomWithManagement(
                """
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                      <version>2.9.10</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                """);

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text()).contains("<version>2.25.4</version>");
        assertThat(result.text()).doesNotContain("<version>2.9.10</version>");
    }

    @Test
    void addsDependencyManagementSectionForTransitivePackage() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.apache.logging.log4j</groupId>
                      <artifactId>log4j-core</artifactId>
                      <version>2.14.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """;
        String expected = pom.replace("  <dependencies>",
                "  <dependencyManagement>\n"
                        + "    <dependencies>\n"
                        + "      <dependency>\n"
                        + "        <groupId>org.apache.logging.log4j</groupId>\n"
                        + "        <artifactId>log4j-api</artifactId>\n"
                        + "        <version>2.25.4</version>\n"
                        + "      </dependency>\n"
                        + "    </dependencies>\n"
                        + "  </dependencyManagement>\n"
                        + "  <dependencies>");

        PomEdit.Result result =
                PomEdit.apply(pom, "org.apache.logging.log4j:log4j-api", "2.14.1", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text()).isEqualTo(expected);
    }

    @Test
    void addsDependencyToExistingDependencyManagementWithTabsAndCrlf() throws Exception {
        String pom = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\r\n"
                + "\t<modelVersion>4.0.0</modelVersion>\r\n"
                + "\t<groupId>com.example</groupId>\r\n"
                + "\t<artifactId>svc</artifactId>\r\n"
                + "\t<version>1.0.0</version>\r\n"
                + "\t<dependencyManagement>\r\n"
                + "\t\t<dependencies>\r\n"
                + "\t\t\t<dependency>\r\n"
                + "\t\t\t\t<groupId>other</groupId>\r\n"
                + "\t\t\t\t<artifactId>thing</artifactId>\r\n"
                + "\t\t\t\t<version>1.0</version>\r\n"
                + "\t\t\t</dependency>\r\n"
                + "\t\t</dependencies>\r\n"
                + "\t</dependencyManagement>\r\n"
                + "</project>\r\n";
        String expected = pom.replace("\t\t</dependencies>\r\n\t</dependencyManagement>",
                "\t\t\t<dependency>\r\n"
                        + "\t\t\t\t<groupId>org.apache.logging.log4j</groupId>\r\n"
                        + "\t\t\t\t<artifactId>log4j-api</artifactId>\r\n"
                        + "\t\t\t\t<version>2.25.4</version>\r\n"
                        + "\t\t\t</dependency>\r\n"
                        + "\t\t</dependencies>\r\n"
                        + "\t</dependencyManagement>");

        PomEdit.Result result =
                PomEdit.apply(pom, "org.apache.logging.log4j:log4j-api", "2.14.1", "2.25.4");

        assertThat(result.text()).isEqualTo(expected);
    }

    @Test
    void addsDependencyManagementEntryWhenDependencyHasNoVersion() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """;

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text())
                .contains("<dependencyManagement>")
                .contains("<artifactId>jackson-databind</artifactId>\n        <version>2.25.4</version>")
                .contains("  <dependencies>\n    <dependency>\n      <groupId>com.fasterxml.jackson.core</groupId>"
                        + "\n      <artifactId>jackson-databind</artifactId>\n    </dependency>");
    }

    @Test
    void addsVersionToExistingManagedEntryWithoutVersion() throws Exception {
        String pom = pomWithManagement(
                """
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                """);

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text()).isEqualTo(pom.replace(
                "      <artifactId>jackson-databind</artifactId>\n",
                "      <artifactId>jackson-databind</artifactId>\n      <version>2.25.4</version>\n"));
    }

    @Test
    void changesManagedVersionWhenDependencyDeclaresNoVersion() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.fasterxml.jackson.core</groupId>
                        <artifactId>jackson-databind</artifactId>
                        <version>2.9.10</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """;

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text()).isEqualTo(pom.replace(
                "<version>2.9.10</version>", "<version>2.25.4</version>"));
    }

    @Test
    void addsEntryToSelfClosingDependenciesAndSingleLineSiblingsStayInline() throws Exception {
        String selfClosing = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <dependencyManagement>
                    <dependencies/>
                  </dependencyManagement>
                </project>
                """;
        PomEdit.Result added = PomEdit.apply(selfClosing, JACKSON, "2.9.10", "2.25.4");
        assertThat(added.text())
                .contains("<dependencies>")
                .contains("<version>2.25.4</version>")
                .contains("</dependencies>");

        String singleLine = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <dependencyManagement>
                    <dependencies>
                      <dependency><groupId>other</groupId><artifactId>thing</artifactId><version>1.0</version></dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """;
        PomEdit.Result inline = PomEdit.apply(singleLine, JACKSON, "2.9.10", "2.25.4");
        assertThat(inline.text()).contains(
                "      <dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>"
                        + "<version>2.25.4</version></dependency>");
    }

    @Test
    void changesBothDependenciesWithDifferentClassifiers() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>native-lib</artifactId>
                      <version>1.0</version>
                      <classifier>linux</classifier>
                    </dependency>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>native-lib</artifactId>
                      <version>1.0</version>
                      <classifier>osx</classifier>
                    </dependency>
                  </dependencies>
                </project>
                """;

        PomEdit.Result result = PomEdit.apply(pom, "com.example:native-lib", "1.0", "1.1");

        assertThat(result.changedIn()).isEqualTo("dependency");
        assertThat(result.text()).doesNotContain("<version>1.0</version>");
        assertThat(result.text().split("<version>1.1</version>", -1)).hasSize(3);
    }

    @Test
    void refusesCasesThatCannotBeChangedSafely() {
        assertRefused("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                  <version>${missing.version}</version>
                </dependency></dependencies></project>
                """, "not defined");
        assertRefused("""
                <project>
                  <properties><missing.version>2.9.10</missing.version></properties>
                  <profiles><profile><properties><missing.version>2.9.10</missing.version></properties></profile></profiles>
                  <dependencies><dependency>
                    <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                    <version>${missing.version}</version>
                  </dependency></dependencies>
                </project>
                """, "profile");
        assertRefused("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                  <version>[2.9,3.0)</version>
                </dependency></dependencies></project>
                """, "range");
        assertRefused("""
                <project>
                  <profiles><profile><dependencies><dependency>
                    <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                    <version>2.9.10</version>
                  </dependency></dependencies></profile></profiles>
                </project>
                """, "profile");
        assertRefused("""
                <project><dependencies>
                  <dependency>
                    <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                    <version>2.9.10</version>
                  </dependency>
                  <dependency>
                    <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                    <version>2.9.9</version>
                  </dependency>
                </dependencies></project>
                """, "different versions");
    }

    @Test
    void detectsModulePomsAndModuleLists() {
        assertThat(PomEdit.modules("""
                <project><modules><module>app</module><module>lib</module></modules></project>
                """)).containsExactly("app", "lib");
        assertThat(PomEdit.modules("<project></project>")).isEmpty();
        assertThat(PomEdit.moduleSetsVersion("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                  <version>2.9.10</version>
                </dependency></dependencies></project>
                """, JACKSON)).isTrue();
        assertThat(PomEdit.moduleSetsVersion("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                </dependency></dependencies></project>
                """, JACKSON)).isFalse();
    }

    private static void assertRefused(String pom, String message) {
        assertThatThrownBy(() -> PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(PomEdit.EditException.class)
                .hasMessageContaining(message);
    }

    private static String pomWithManagement(String management) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  %s
                </project>
                """.formatted(management.stripIndent().strip());
    }
}
