package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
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
    void usesCrOnlyLineEndingsForNewLines() throws Exception {
        String lfPom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>other</groupId>
                        <artifactId>thing</artifactId>
                        <version>1.0</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """;
        String pom = lfPom.replace("\n", "\r");

        PomEdit.Result result =
                PomEdit.apply(pom, "org.apache.logging.log4j:log4j-api", "2.14.1", "2.25.4");

        assertThat(result.text().replace("\r", "")).doesNotContain("\n");
        assertThat(result.text()).contains(
                "\r      <dependency>\r"
                        + "        <groupId>org.apache.logging.log4j</groupId>\r"
                        + "        <artifactId>log4j-api</artifactId>\r"
                        + "        <version>2.25.4</version>\r"
                        + "      </dependency>");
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
    void refusesManagedEntryWithoutVersionAndRareDependencyManagementForms() {
        String managedWithoutVersion = pomWithManagement(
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
        assertThatThrownBy(() -> PomEdit.apply(managedWithoutVersion, JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("managed entry")
                .hasMessageContaining("add one by hand");
        assertThatThrownBy(() -> PomEdit.apply(pomWithManagement("<dependencyManagement></dependencyManagement>"),
                        JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("dependencyManagement")
                .hasMessageContaining("by hand");
        assertThatThrownBy(() -> PomEdit.apply(pomWithManagement("<dependencyManagement/>"),
                        JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("self-closing")
                .hasMessageContaining("by hand");
        assertThatThrownBy(() -> PomEdit.apply(pomWithManagement(
                        "<dependencyManagement><dependencies/></dependencyManagement>"),
                        JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("self-closing")
                .hasMessageContaining("by hand");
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
    void addedEntryCopiesTheIndentationOfItsNeighbours() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement>
                    <dependencies>
                        <dependency>
                              <groupId>other</groupId>
                              <artifactId>thing</artifactId>
                              <version>1.0</version>
                        </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """;
        String expected = pom.replace("    </dependencies>",
                "        <dependency>\n"
                        + "              <groupId>com.fasterxml.jackson.core</groupId>\n"
                        + "              <artifactId>jackson-databind</artifactId>\n"
                        + "              <version>2.25.4</version>\n"
                        + "        </dependency>\n"
                        + "    </dependencies>");

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.text()).isEqualTo(expected);
    }

    @Test
    void listsAPluginUsingTheSamePropertyInAlsoChanges() throws Exception {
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
                  </dependencies>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.example</groupId>
                        <artifactId>example-plugin</artifactId>
                        <version>${jackson.version}</version>
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>plugin-dep</artifactId>
                            <version>${jackson.version}</version>
                          </dependency>
                        </dependencies>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """;

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("property");
        assertThat(result.alsoChanges()).containsExactly(
                "com.fasterxml.jackson.core:jackson-core",
                "org.example:example-plugin",
                "com.example:plugin-dep");
        assertThat(result.text()).contains("<jackson.version>2.25.4</jackson.version>");
    }

    @Test
    void addsTheEntryToAnEmptyDependenciesElement() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement>
                    <dependencies>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """;
        String expected = pom.replace("    </dependencies>",
                "      <dependency>\n"
                        + "        <groupId>com.fasterxml.jackson.core</groupId>\n"
                        + "        <artifactId>jackson-databind</artifactId>\n"
                        + "        <version>2.25.4</version>\n"
                        + "      </dependency>\n"
                        + "    </dependencies>");

        PomEdit.Result result = PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4");

        assertThat(result.changedIn()).isEqualTo("dependencyManagement");
        assertThat(result.text()).isEqualTo(expected);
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
    void resolvesPropertyExpressionsInDependencyCoordinatesAndRefusesUnresolvedOnes() throws Exception {
        String pom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.netty</groupId>
                  <artifactId>netty-handler</artifactId>
                  <version>4.1.100.Final</version>
                  <properties>
                    <netty.group>io.netty</netty.group>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>${project.groupId}</groupId>
                      <artifactId>netty-common</artifactId>
                      <version>4.1.100.Final</version>
                    </dependency>
                    <dependency>
                      <groupId>${netty.group}</groupId>
                      <artifactId>netty-buffer</artifactId>
                      <version>4.1.100.Final</version>
                    </dependency>
                  </dependencies>
                </project>
                """;

        PomEdit.Result projectGroup =
                PomEdit.apply(pom, "io.netty:netty-common", "4.1.100.Final", "4.1.108.Final");
        assertThat(projectGroup.changedIn()).isEqualTo("dependency");
        assertThat(projectGroup.text())
                .contains("<artifactId>netty-common</artifactId>\n      <version>4.1.108.Final</version>")
                .doesNotContain("<dependencyManagement>");
        assertThat(projectGroup.text()).contains(
                "<artifactId>netty-buffer</artifactId>\n      <version>4.1.100.Final</version>");

        PomEdit.Result ownProperty =
                PomEdit.apply(pom, "io.netty:netty-buffer", "4.1.100.Final", "4.1.108.Final");
        assertThat(ownProperty.changedIn()).isEqualTo("dependency");
        assertThat(ownProperty.text()).contains(
                "<artifactId>netty-buffer</artifactId>\n      <version>4.1.108.Final</version>");

        String inheritedVersion = """
                <project>
                  <parent>
                    <groupId>io.netty</groupId>
                    <artifactId>netty-parent</artifactId>
                    <version>4.1.100.Final</version>
                  </parent>
                  <artifactId>netty-handler</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>${project.groupId}</groupId>
                      <artifactId>netty-common</artifactId>
                      <version>${project.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """;
        assertThatThrownBy(() -> PomEdit.apply(
                        inheritedVersion, "io.netty:netty-common", "4.1.100.Final", "4.1.108.Final"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("not defined");

        String unresolved = """
                <project>
                  <groupId>io.netty</groupId>
                  <dependencies>
                    <dependency>
                      <groupId>${unknown.group}</groupId>
                      <artifactId>thing</artifactId>
                      <version>1.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """;
        assertThatThrownBy(() -> PomEdit.apply(unresolved, "io.netty:other", "1.0", "2.0"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("unresolved property")
                .hasMessageContaining("cannot tell");

        String profileExpression = """
                <project>
                  <groupId>io.netty</groupId>
                  <profiles>
                    <profile>
                      <dependencies>
                        <dependency>
                          <groupId>${project.groupId}</groupId>
                          <artifactId>netty-common</artifactId>
                          <version>4.1.100.Final</version>
                        </dependency>
                      </dependencies>
                    </profile>
                  </profiles>
                </project>
                """;
        assertThatThrownBy(() -> PomEdit.apply(profileExpression, "io.netty:netty-common", "4.1.100.Final",
                        "4.1.108.Final"))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("profile");
    }

    @Test
    void derivesIndentationFromElementLinesNotCommentsOrText() throws Exception {
        String licensePom = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n"
                + "  <!--\n"
                + " Licensed to the Apache Software Foundation (ASF) under one\n"
                + " or more contributor license agreements. See the NOTICE file\n"
                + " -->\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>com.example</groupId>\n"
                + "  <artifactId>svc</artifactId>\n"
                + "  <version>1.0.0</version>\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>org.apache.logging.log4j</groupId>\n"
                + "      <artifactId>log4j-core</artifactId>\n"
                + "      <version>2.14.1</version>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "</project>\n";

        PomEdit.Result license =
                PomEdit.apply(licensePom, "org.apache.logging.log4j:log4j-api", "2.14.1", "2.25.4");

        assertThat(license.text()).contains("""
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.apache.logging.log4j</groupId>
                        <artifactId>log4j-api</artifactId>
                        <version>2.25.4</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                """);
        assertThat(license.text()).doesNotContain("     <dependencies>");

        String tabBlockPom = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<project>\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>com.example</groupId>\n"
                + "  <artifactId>svc</artifactId>\n"
                + "  <version>1.0.0</version>\n"
                + "  <properties>\n"
                + "    <x>1</x>\n"
                + "  </properties>\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>org.apache.logging.log4j</groupId>\n"
                + "      <artifactId>log4j-core</artifactId>\n"
                + "      <version>2.14.1</version>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "\t<build>\n"
                + "\t\t<plugins>\n"
                + "\t\t\t<plugin>\n"
                + "\t\t\t\t<groupId>org.apache.maven.plugins</groupId>\n"
                + "\t\t\t\t<artifactId>maven-compiler-plugin</artifactId>\n"
                + "\t\t\t</plugin>\n"
                + "\t\t</plugins>\n"
                + "\t</build>\n"
                + "</project>\n";

        PomEdit.Result tabBlock =
                PomEdit.apply(tabBlockPom, "org.apache.logging.log4j:log4j-api", "2.14.1", "2.25.4");

        assertThat(tabBlock.text()).contains("""
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.apache.logging.log4j</groupId>
                        <artifactId>log4j-api</artifactId>
                        <version>2.25.4</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                """);
        String inserted = tabBlock.text().substring(
                tabBlock.text().indexOf("<dependencyManagement>") - 2,
                tabBlock.text().indexOf("</dependencyManagement>") + "</dependencyManagement>".length());
        assertThat(inserted).doesNotContain("\t");
    }

    @Test
    void detectsModulePomsAndModuleLists() throws Exception {
        assertThat(PomEdit.modules("""
                <project><modules><module>app</module><module>lib</module></modules></project>
                """)).containsExactly("app", "lib");
        assertThat(PomEdit.modules("""
                <project>
                  <profiles><profile><modules><module>profile-module</module></modules></profile></profiles>
                  <modules><module>app</module></modules>
                </project>
                """)).containsExactly("app", "profile-module");
        assertThat(PomEdit.setsVersion("""
                <project>
                  <parent><groupId>com.fasterxml.jackson.core</groupId><artifactId>parent</artifactId>
                    <version>1.0</version></parent>
                  <artifactId>module</artifactId>
                  <dependencies><dependency>
                    <groupId>${project.groupId}</groupId><artifactId>jackson-databind</artifactId>
                    <version>2.9.10</version>
                  </dependency></dependencies>
                </project>
                """, JACKSON)).isTrue();
        assertThatThrownBy(() -> PomEdit.setsVersion("""
                <project><dependencies><dependency>
                  <groupId>${unknown.group}</groupId><artifactId>jackson-databind</artifactId>
                  <version>2.9.10</version>
                </dependency></dependencies></project>
                """, JACKSON))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("unresolved property");
        assertThat(PomEdit.setsVersion("""
                <project>
                  <profiles><profile><dependencies><dependency>
                    <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                    <version>2.9.10</version>
                  </dependency></dependencies></profile></profiles>
                </project>
                """, JACKSON)).isTrue();
        assertThat(PomEdit.modules("<project></project>")).isEmpty();
        assertThat(PomEdit.setsVersion("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                  <version>2.9.10</version>
                </dependency></dependencies></project>
                """, JACKSON)).isTrue();
        assertThat(PomEdit.setsVersion("""
                <project><dependencies><dependency>
                  <groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>
                </dependency></dependencies></project>
                """, JACKSON)).isFalse();
    }

    private static void assertRefused(String pom, String message) {
        assertThatThrownBy(() -> PomEdit.apply(pom, JACKSON, "2.9.10", "2.25.4"))
                .isInstanceOf(EditException.class)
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
