package io.github.isinghayush007.jarhound.workspace;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads Maven's build output into the failed step, short errors and progress messages as lines arrive. */
final class BuildOutput {

    private static final int MAX_ERROR_LINES = 20;
    private static final int MAX_ERROR_CHARS = 4_000;
    private static final int MAX_TEST_MESSAGE_CHARS = 300;
    private static final int MAX_RECENT_LINES = 20;
    private static final int MAX_FALLBACK_LINES = 5;
    private static final int MAX_FALLBACK_LINE_CHARS = 500;
    private static final Pattern ANSI = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern CONTROLS = Pattern.compile("\\p{Cntrl}");
    private static final Pattern REACTOR =
            Pattern.compile("^\\[INFO]\\s+Building\\s+.*\\[(\\d+)/(\\d+)]\\s*$");
    private static final Pattern GOAL_LINE = Pattern.compile("^\\[INFO]\\s+---\\s+(.+?)\\s+---\\s*$");
    private static final Pattern TEST_FAILURE = Pattern.compile(
            "^([\\w$.]+)\\.(.+?)\\s+(?:--\\s+)?Time elapsed:.*<<<\\s*(?:FAILURE|ERROR)!.*$");
    private static final Pattern OLD_TEST_FAILURE = Pattern.compile(
            "^([\\w$]+)\\(([\\w$.]+)\\)\\s+(?:--\\s+)?Time elapsed:.*<<<\\s*(?:FAILURE|ERROR)!.*$");
    private static final Pattern REACTOR_SUMMARY = Pattern.compile(
            "^.*\\.{4,}\\s+(?:SUCCESS|FAILURE|SKIPPED)(?:\\s+\\[[^]]*])?\\s*$");
    private static final Pattern SUMMARY_LINE = Pattern.compile("^([\\w$.]+)\\.([\\w$]+):(\\d+)(?:\\s+(.*))?$");
    private static final Pattern LEVEL = Pattern.compile("^\\[[A-Z]+]");
    private static final Pattern STACK_FRAME = Pattern.compile("^at\\s+(?:[\\w.@$-]+/+)?[\\w$.<>]+\\(.*\\)$");

    private final Path workspaceRoot;
    private final String serviceName;
    private final Consumer<String> goalStarted;
    private final List<String> errors = new ArrayList<>();
    private final Set<String> seenErrors = new HashSet<>();
    private final Set<String> emittedTests = new HashSet<>();
    private final Deque<String> recentOutput = new ArrayDeque<>();
    private final StringBuilder pendingTestMessage = new StringBuilder();
    private int errorChars;
    private String lastGoal;
    private String reactorPosition;
    private String pendingTest;
    private boolean inTestSummary;

    BuildOutput(Path workspaceRoot, String serviceName, Consumer<String> goalStarted) {
        this.workspaceRoot = workspaceRoot;
        this.serviceName = serviceName;
        this.goalStarted = goalStarted;
    }

    synchronized void accept(String rawLine) {
        String line = rawLine.indexOf('\u001B') >= 0 ? ANSI.matcher(rawLine).replaceAll("") : rawLine;
        String trimmed = line.strip();
        if (!trimmed.isEmpty()) {
            if (recentOutput.size() == MAX_RECENT_LINES) {
                recentOutput.removeFirst();
            }
            recentOutput.addLast(trimmed);
        }
        if (pendingTest != null && handlePendingTest(line, trimmed)) {
            return;
        }
        if (trimmed.startsWith("[INFO]")) {
            if (!handleReactor(trimmed)) {
                handleGoal(trimmed);
            }
            return;
        }
        if (!trimmed.startsWith("[ERROR]") && !trimmed.startsWith("[FATAL]")) {
            return;
        }
        handleError(stripPrefix(trimmed));
    }

    String failedStep() {
        return lastGoal;
    }

    synchronized List<String> errors() {
        return List.copyOf(errors);
    }

    /** Returns the last short output lines when Maven failed without printing an error line. */
    synchronized List<String> fallbackErrors(String error) {
        List<String> fallback = new ArrayList<>();
        for (String line : recentOutput) {
            if (line.startsWith("[INFO]")
                    || line.startsWith("[WARNING]")
                    || line.startsWith("[ERROR]")
                    || line.startsWith("[FATAL]")) {
                continue;
            }
            String cleaned = clean(line);
            if (cleaned.isEmpty() || isNoise(cleaned)) {
                continue;
            }
            fallback.add(cleaned.length() <= MAX_FALLBACK_LINE_CHARS
                    ? cleaned
                    : cleaned.substring(0, MAX_FALLBACK_LINE_CHARS));
        }
        if (fallback.size() > MAX_FALLBACK_LINES) {
            fallback = fallback.subList(fallback.size() - MAX_FALLBACK_LINES, fallback.size());
        }
        return fallback.isEmpty() ? List.of(clean(error)) : List.copyOf(fallback);
    }

    /** Makes workspace paths relative, shortens the home folder to ~ and removes control characters. */
    String clean(String text) {
        String root = workspaceRoot.toString();
        String relative = text.replace(root + "/", "").replace(root + "\\", "").replace(root, ".");
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            relative = relative.replace(home + "/", "~/").replace(home + "\\", "~\\").replace(home, "~");
        }
        return CONTROLS.matcher(relative).replaceAll(" ").strip();
    }

    private boolean handleReactor(String trimmed) {
        Matcher matcher = REACTOR.matcher(trimmed);
        if (!matcher.matches()) {
            return false;
        }
        // A single-module build has no reactor position; a build of several modules prints [i/n].
        reactorPosition = Integer.parseInt(matcher.group(2)) > 1
                ? "[" + matcher.group(1) + "/" + matcher.group(2) + "]"
                : null;
        return true;
    }

    private boolean handleGoal(String trimmed) {
        Matcher matcher = GOAL_LINE.matcher(trimmed);
        if (!matcher.matches()) {
            return false;
        }
        String body = matcher.group(1).strip();
        String project = null;
        int at = body.lastIndexOf(" @ ");
        if (at >= 0) {
            project = body.substring(at + 3).strip();
            body = body.substring(0, at).strip();
        }
        int paren = body.lastIndexOf(" (");
        if (paren > 0 && body.endsWith(")")) {
            body = body.substring(0, paren).strip();
        }
        String goal = shortGoal(body);
        if (goal == null) {
            return false;
        }
        lastGoal = goal;
        if (goalStarted != null) {
            goalStarted.accept(progressMessage(goal, project));
        }
        return true;
    }

    /** Turns the plugin coordinate of a goal line into prefix:goal, or returns null for any other line. */
    private static String shortGoal(String body) {
        if (body.isEmpty() || body.contains(" ")) {
            return null;
        }
        String[] parts = body.split(":");
        if (parts.length < 2 || parts.length > 4) {
            return null;
        }
        for (String part : parts) {
            if (!part.matches("[A-Za-z0-9_.-]+")) {
                return null;
            }
        }
        String goal = parts[parts.length - 1];
        String plugin = parts.length == 4 ? parts[1] : parts[0];
        plugin = plugin.replaceFirst("^maven-", "").replaceFirst("-plugin$", "");
        return plugin.isEmpty() ? null : plugin + ":" + goal;
    }

    private String progressMessage(String goal, String project) {
        String name = project == null || project.isBlank() ? serviceName : clean(project);
        String prefix = reactorPosition == null ? "" : reactorPosition + " ";
        return prefix + name + ": " + goal;
    }

    private boolean handlePendingTest(String line, String trimmed) {
        if (trimmed.isEmpty()) {
            return true;
        }
        if (isStackFrame(line)) {
            finishPendingTest();
            return true;
        }
        if (LEVEL.matcher(trimmed).find()) {
            finishPendingTest();
            return false;
        }
        if (pendingTestMessage.length() < MAX_TEST_MESSAGE_CHARS) {
            if (!pendingTestMessage.isEmpty()) {
                pendingTestMessage.append(' ');
            }
            int remaining = MAX_TEST_MESSAGE_CHARS - pendingTestMessage.length();
            pendingTestMessage.append(trimmed.length() <= remaining ? trimmed : trimmed.substring(0, remaining));
        }
        return true;
    }

    private void finishPendingTest() {
        String test = pendingTest;
        pendingTest = null;
        String message = pendingTestMessage.toString().strip();
        pendingTestMessage.setLength(0);
        addError(message.isEmpty() ? test : test + ": " + message);
        emittedTests.add(testKey(test));
    }

    private void handleError(String message) {
        if (errors.size() >= MAX_ERROR_LINES || errorChars >= MAX_ERROR_CHARS) {
            return;
        }
        message = MavenProcess.HELP_SUFFIX.matcher(message).replaceFirst("").strip();
        if (message.isEmpty()
                || message.equals("COMPILATION ERROR :")
                || message.equals("COMPILATION ERROR:")
                || message.equals("BUILD FAILURE")) {
            return;
        }
        if (message.equals("Failures:") || message.equals("Errors:")) {
            inTestSummary = true;
            return;
        }
        if (message.startsWith("Tests run:")) {
            inTestSummary = false;
            return;
        }
        if (inTestSummary) {
            Matcher summary = SUMMARY_LINE.matcher(message);
            if (summary.matches()) {
                String key = simpleName(summary.group(1)) + "." + summary.group(2);
                if (!emittedTests.contains(key)) {
                    emittedTests.add(key);
                    String detail = summary.group(4) == null ? "" : summary.group(4).strip();
                    addError(detail.isEmpty() ? key : key + ": " + detail);
                }
                return;
            }
            if (message.startsWith("Failed to execute goal") || message.startsWith("Please refer")) {
                inTestSummary = false;
            }
        }
        Matcher failure = TEST_FAILURE.matcher(message);
        if (failure.matches()) {
            pendingTest = failure.group(1) + "." + failure.group(2);
            return;
        }
        Matcher oldFailure = OLD_TEST_FAILURE.matcher(message);
        if (oldFailure.matches()) {
            pendingTest = oldFailure.group(2) + "." + oldFailure.group(1);
            return;
        }
        if (isNoise(message)) {
            return;
        }
        addError(message);
    }

    private void addError(String text) {
        String cleaned = clean(text);
        if (cleaned.isEmpty() || !seenErrors.add(cleaned)) {
            return;
        }
        if (errors.size() >= MAX_ERROR_LINES || errorChars >= MAX_ERROR_CHARS) {
            return;
        }
        int remaining = MAX_ERROR_CHARS - errorChars;
        String stored = cleaned.length() <= remaining ? cleaned : cleaned.substring(0, remaining);
        errors.add(stored);
        errorChars += stored.length();
    }

    private static String stripPrefix(String trimmed) {
        String message = trimmed;
        while (message.startsWith("[ERROR]") || message.startsWith("[FATAL]")) {
            message = message.substring(message.indexOf(']') + 1).strip();
        }
        return message;
    }

    private static boolean isStackFrame(String line) {
        return STACK_FRAME.matcher(line.strip()).matches();
    }

    private static boolean isNoise(String message) {
        return message.startsWith("->")
                || message.startsWith("[Help")
                || message.contains("cwiki.apache.org")
                || message.startsWith("To see the full stack trace")
                || message.startsWith("Re-run Maven")
                || message.startsWith("For more information about")
                || message.startsWith("Please refer to")
                || message.startsWith("After correcting the problems")
                || message.startsWith("mvn <args> -rf")
                || message.startsWith("mvn [args] -r")
                || (message.startsWith("See ") && message.contains("surefire-reports"))
                || message.startsWith("See dump files")
                || REACTOR_SUMMARY.matcher(message).matches()
                || message.startsWith("Caused by:")
                || (message.startsWith("... ") && message.endsWith(" more"))
                || STACK_FRAME.matcher(message).matches();
    }

    private static String testKey(String test) {
        int dot = test.lastIndexOf('.');
        if (dot <= 0) {
            return test;
        }
        return simpleName(test.substring(0, dot)) + "." + test.substring(dot + 1);
    }

    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }
}
