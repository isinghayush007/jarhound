package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BuildOutputTest {

    @Test
    void readsMavenThreeMavenFourAndOtherGoalLines() {
        List<String> messages = new ArrayList<>();
        BuildOutput output = new BuildOutput(Path.of("/tmp/workspace"), "orders-service", messages::add);

        output.accept("[INFO] --- resources:3.3.1:resources (default-resources) @ orders-service ---");
        output.accept("[INFO] --- compiler:compile (default-compile) @ orders-service ---");
        output.accept("[INFO] --- org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test "
                + "(default-test) @ orders-service ---");
        output.accept("[INFO] --- maven-jar-plugin:3.4.1:jar @ orders-service ---");
        output.accept("[INFO] --- not a goal line at all ---");
        output.accept("[INFO] ------------------------------------------------------------------------");

        assertThat(messages).containsExactly(
                "orders-service: resources:resources",
                "orders-service: compiler:compile",
                "orders-service: surefire:test",
                "orders-service: jar:jar");
        assertThat(output.failedStep()).isEqualTo("jar:jar");
    }

    @Test
    void prefixesTheReactorPositionInABuildOfSeveralModules() {
        List<String> messages = new ArrayList<>();
        BuildOutput output = new BuildOutput(Path.of("/tmp/workspace"), "multi", messages::add);

        output.accept("[INFO] Building multi 1.0.0 [1/3]");
        output.accept("[INFO] --- resources:3.3.1:resources (default-resources) @ multi ---");
        output.accept("[INFO] Building b 1.0.0                                                    [3/3]");
        output.accept("[INFO] --- compiler:3.13.0:compile (default-compile) @ b ---");

        assertThat(messages).containsExactly("[1/3] multi: resources:resources", "[3/3] b: compiler:compile");
    }

    @Test
    void makesPathsRelativeAndKeepsOrderWithoutDuplicatesHelpOrStackTraces() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "orders-service", null);

        output.accept("[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---");
        output.accept("[ERROR] COMPILATION ERROR : ");
        output.accept("[ERROR] /home/user/workspace/orders-service/src/main/java/App.java:[2,65] cannot find symbol");
        output.accept("[INFO] 1 error");
        output.accept("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile "
                + "(default-compile) on project orders-service: Compilation failure");
        output.accept("[ERROR] /home/user/workspace/orders-service/src/main/java/App.java:[2,65] cannot find symbol");
        output.accept("[ERROR]   symbol:   variable foo");
        output.accept("[ERROR]   location: class com.example.App");
        output.accept("[ERROR] -> [Help 1]");
        output.accept("[ERROR] ");
        output.accept("[ERROR] To see the full stack trace of the errors, re-run Maven with the -e switch.");
        output.accept("[ERROR] Re-run Maven using the -X switch to enable full debug logging.");
        output.accept("[ERROR] For more information about the errors and possible solutions, please read the "
                + "following articles:");
        output.accept("[ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/MojoFailureException");
        output.accept("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.3:compile "
                + "(default-compile) on project junit: Compilation failure -> [Help 1]");

        assertThat(output.errors()).containsExactly(
                "orders-service/src/main/java/App.java:[2,65] cannot find symbol",
                "Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile "
                        + "(default-compile) on project orders-service: Compilation failure",
                "symbol:   variable foo",
                "location: class com.example.App",
                "Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.3:compile "
                        + "(default-compile) on project junit: Compilation failure");
    }

    @Test
    void dropsMavenThreeTenMavenFourAndSurefireThreeBoilerplate() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "b", null);

        output.accept("[ERROR] BUILD FAILURE");
        output.accept("[ERROR] b .................................................. FAILURE [  0.045 s]");
        output.accept("[ERROR] multi ............................................. SUCCESS [  0.012 s]");
        output.accept("[ERROR] mvn [args] -r");
        output.accept("[ERROR] See junit4new/target/surefire-reports for the individual test results.");
        output.accept("[ERROR] See dump files (if any exist) [date].dump, [date]-jvmRun[N].dump, "
                + "[date].dumpstream.");
        output.accept("[ERROR] /home/user/workspace/b/src/main/java/B.java:[1,10] cannot find symbol");

        assertThat(output.errors()).containsExactly("b/src/main/java/B.java:[1,10] cannot find symbol");
    }

    @Test
    void readsTheOldSurefireHeaderAndShortensTheHomeFolder() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "junit4test", null);

        output.accept("[ERROR] adds(com.example.AppTest)  Time elapsed: 0.007 s  <<< FAILURE!");
        output.accept("java.lang.AssertionError: expected:<3> but was:<2>");
        output.accept("\tat org.junit.Assert.fail(Assert.java:89)");
        output.accept("[ERROR] Failures: ");
        output.accept("[ERROR]   AppTest.adds:4 expected:<3> but was:<2>");
        output.accept("[ERROR] Failed to execute goal on project junit4test: "
                + System.getProperty("user.home") + "/.m2/repository/x");

        assertThat(output.errors()).containsExactly(
                "com.example.AppTest.adds: java.lang.AssertionError: expected:<3> but was:<2>",
                "Failed to execute goal on project junit4test: ~/.m2/repository/x");
    }

    @Test
    void namesAFailedTestWithItsClassMethodAndMessage() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "test-fail", null);

        output.accept("[INFO] --- surefire:3.2.5:test (default-test) @ test-fail ---");
        output.accept("[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.021 s "
                + "<<< FAILURE! -- in com.example.AppTest");
        output.accept("[ERROR] com.example.AppTest.adds -- Time elapsed: 0.012 s <<< FAILURE!");
        output.accept("org.opentest4j.AssertionFailedError: expected: <3> but was: <2>");
        output.accept("\tat org.junit.jupiter.api.Assertions.assertEquals(Assertions.java:531)");
        output.accept("\tat com.example.AppTest.adds(AppTest.java:4)");
        output.accept("[INFO] ");
        output.accept("[ERROR] Failures: ");
        output.accept("[ERROR]   AppTest.adds:4 expected: <3> but was: <2>");
        output.accept("[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0");
        output.accept("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test "
                + "(default-test) on project test-fail: There are test failures.");

        assertThat(output.errors()).containsExactly(
                "com.example.AppTest.adds: org.opentest4j.AssertionFailedError: expected: <3> but was: <2>",
                "Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test "
                        + "(default-test) on project test-fail: There are test failures.");
    }

    @Test
    void capsErrorsAtTwentyLinesAndFourThousandCharacters() {
        BuildOutput output = new BuildOutput(Path.of("/tmp/workspace"), "big", null);

        for (int i = 0; i < 30; i++) {
            output.accept("[ERROR] " + "x".repeat(300) + " line " + i);
        }

        assertThat(output.errors()).hasSizeLessThanOrEqualTo(20);
        assertThat(output.errors().stream().mapToInt(String::length).sum()).isLessThanOrEqualTo(4_000);
        assertThat(String.join("", output.errors())).contains("line 0");
    }

    @Test
    void collectsAllAssertJMessageLinesAndDropsTheBareSummaryLine() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "assertj-fail", null);

        output.accept("[INFO] --- surefire:3.2.5:test (default-test) @ assertj-fail ---");
        output.accept("[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.083 s "
                + "<<< FAILURE! -- in demo.SumTest");
        output.accept("[ERROR] demo.SumTest.assertjFails -- Time elapsed: 0.054 s <<< FAILURE!");
        output.accept("org.opentest4j.AssertionFailedError: ");
        output.accept("");
        output.accept("expected: 6");
        output.accept(" but was: 4");
        output.accept("\tat demo.SumTest.assertjFails(SumTest.java:4)");
        output.accept("\tat java.base/jdk.internal.reflect.DirectConstructorHandleAccessor.newInstance("
                + "DirectConstructorHandleAccessor.java:62)");
        output.accept("\tat app//demo.SumTest.assertjFails(SumTest.java:4)");
        output.accept("\tat java.base@21.0.1/java.util.ArrayList.forEach(ArrayList.java:1596)");
        output.accept("[INFO] ");
        output.accept("[INFO] Results:");
        output.accept("[ERROR] Failures: ");
        output.accept("[ERROR]   SumTest.assertjFails:4 ");
        output.accept("expected: 6");
        output.accept(" but was: 4");
        output.accept("[INFO] ");
        output.accept("[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0");
        output.accept("[INFO] BUILD FAILURE");
        output.accept("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test "
                + "(default-test) on project assertj-fail: There are test failures.");

        assertThat(output.errors()).containsExactly(
                "demo.SumTest.assertjFails: org.opentest4j.AssertionFailedError: expected: 6 but was: 4",
                "Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test "
                        + "(default-test) on project assertj-fail: There are test failures.");
    }

    @Test
    void limitsTheMessageOfOneFailedTestToAboutThreeHundredCharacters() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "long", null);

        output.accept("[ERROR] demo.LongTest.fails -- Time elapsed: 0.054 s <<< FAILURE!");
        for (int i = 0; i < 20; i++) {
            output.accept("message line number " + i + " " + "x".repeat(40));
        }
        output.accept("\tat demo.LongTest.fails(LongTest.java:4)");

        assertThat(output.errors()).singleElement().asString()
                .startsWith("demo.LongTest.fails: message line number 0 ")
                .hasSizeLessThanOrEqualTo("demo.LongTest.fails: ".length() + 300)
                .doesNotContain("\tat ");
    }

    @Test
    void fallsBackToTheLastOutputLinesWhenMavenPrintedNoErrorLine() {
        BuildOutput output = new BuildOutput(Path.of("/home/user/workspace"), "jvmconfig", null);

        output.accept("Unrecognized VM option 'NoSuchOption'");
        output.accept("Error: Could not create the Java Virtual Machine.");
        output.accept("Error: A fatal exception has occurred. Program will exit.");

        assertThat(output.fallbackErrors("Maven exited with code 1.")).containsExactly(
                "Unrecognized VM option 'NoSuchOption'",
                "Error: Could not create the Java Virtual Machine.",
                "Error: A fatal exception has occurred. Program will exit.");

        BuildOutput quiet = new BuildOutput(Path.of("/home/user/workspace"), "quiet", null);
        quiet.accept("[INFO] --- compiler:3.13.0:compile (default-compile) @ quiet ---");
        assertThat(quiet.fallbackErrors("Maven exited with code 137."))
                .containsExactly("Maven exited with code 137.");
    }
}
