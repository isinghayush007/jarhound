package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Understands one typed line: an exit, help, a prompt command, or a question with @resource references. */
final class TypedLine {

    private static final Pattern AT_TOKEN = Pattern.compile("(?:^|[\\s(\\[{<\"'`:;,])@(\\S+)");
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,;:!?'\"`)\\]}>]+$");
    private static final Pattern ARGUMENT_TOKEN = Pattern.compile("\\s*(?:\"([^\"]*)\"|(\\S+))");
    private static final Pattern QUOTED_ARGUMENT = Pattern.compile("\\s*\"([^\"]*)\"");

    sealed interface Input permits Exit, Help, PromptCommand, Question {
    }

    record Exit() implements Input {
    }

    record Help() implements Input {
    }

    record PromptCommand(String server, String name, String argumentText) implements Input {
    }

    record Question(String text, List<ResourceRef> resources) implements Input {
    }

    record ResourceRef(String server, String uri) {

        String raw() {
            return server == null ? uri : server + ":" + uri;
        }
    }

    record ArgumentParse(Map<String, String> values, String error) {

        static ArgumentParse ok(Map<String, String> values) {
            return new ArgumentParse(Map.copyOf(values), null);
        }

        static ArgumentParse error(String message) {
            return new ArgumentParse(Map.of(), message);
        }

        boolean ok() {
            return error == null;
        }
    }

    private TypedLine() {
    }

    static Input parse(String line) {
        String trimmed = line.strip();
        if (trimmed.equals("exit") || trimmed.equals("/exit")) {
            return new Exit();
        }
        if (trimmed.equals("/help")) {
            return new Help();
        }
        if (trimmed.startsWith("/")) {
            return parseCommand(trimmed);
        }
        return parseQuestion(line);
    }

    // Splits "/server:name rest" into its server hint, name and raw argument text.
    private static PromptCommand parseCommand(String trimmed) {
        String[] parts = trimmed.substring(1).split("\\s+", 2);
        String command = parts[0];
        String argumentText = parts.length > 1 ? parts[1].strip() : "";
        int colon = command.indexOf(':');
        if (colon < 0) {
            return new PromptCommand(null, command, argumentText);
        }
        return new PromptCommand(command.substring(0, colon), command.substring(colon + 1), argumentText);
    }

    // Finds @uri tokens that start a word and look like a URI; email addresses and bare @ words stay text.
    private static Question parseQuestion(String line) {
        List<ResourceRef> resources = new ArrayList<>();
        Matcher matcher = AT_TOKEN.matcher(line);
        while (matcher.find()) {
            String token = stripTrailingPunctuation(matcher.group(1));
            ResourceRef reference = toResourceRef(token);
            if (reference != null) {
                resources.add(reference);
            }
        }
        return new Question(line, List.copyOf(resources));
    }

    // Drops punctuation that ends a sentence, such as the full stop in "see @repo://x/pom.xml.".
    private static String stripTrailingPunctuation(String token) {
        return TRAILING_PUNCTUATION.matcher(token).replaceFirst("");
    }

    // A URI needs a colon; "scheme://..." has no server hint, "server:uri" carries the server before the colon.
    private static ResourceRef toResourceRef(String token) {
        int colon = token.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        if (token.startsWith("//", colon + 1)) {
            return new ResourceRef(null, token);
        }
        return new ResourceRef(token.substring(0, colon), token.substring(colon + 1));
    }

    /**
     * Maps the argument text onto the prompt's arguments in order. Quoted arguments keep their spaces,
     * and the last argument takes the rest of the line when it is not quoted. Returns the first problem.
     */
    static ArgumentParse parseArguments(String argumentText, List<PromptArgument> definitions) {
        List<PromptArgument> args = definitions == null ? List.of() : definitions;
        String text = argumentText == null ? "" : argumentText.strip();
        if (args.isEmpty()) {
            return text.isEmpty() ? ArgumentParse.ok(Map.of()) : ArgumentParse.error("too many arguments");
        }
        Map<String, String> values = new LinkedHashMap<>();
        int position = 0;
        for (int index = 0; index < args.size(); index++) {
            if (index == args.size() - 1) {
                String remaining = text.substring(position).stripLeading();
                if (!remaining.isEmpty()) {
                    int start = text.length() - remaining.length();
                    Matcher quoted = QUOTED_ARGUMENT.matcher(text);
                    quoted.region(position, text.length());
                    String value;
                    if (remaining.startsWith("\"")) {
                        if (!quoted.lookingAt()) {
                            return ArgumentParse.error("unclosed quote");
                        }
                        if (!text.substring(quoted.end()).isBlank()) {
                            return ArgumentParse.error("too many arguments");
                        }
                        value = quoted.group(1);
                    } else {
                        value = text.substring(start).strip();
                    }
                    values.put(args.get(index).name(), value);
                }
                break;
            }
            Matcher token = ARGUMENT_TOKEN.matcher(text);
            token.region(position, text.length());
            if (!token.lookingAt()) {
                break;
            }
            String value;
            if (token.group(1) != null) {
                int end = token.end();
                if (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
                    return ArgumentParse.error("unexpected text after the closing quote");
                }
                value = token.group(1);
            } else {
                if (token.group().stripLeading().startsWith("\"")) {
                    return ArgumentParse.error("unclosed quote");
                }
                value = token.group(2);
            }
            values.put(args.get(index).name(), value);
            position = token.end();
        }
        for (PromptArgument argument : args) {
            if (Boolean.TRUE.equals(argument.required()) && !values.containsKey(argument.name())) {
                return ArgumentParse.error("missing required argument " + argument.name());
            }
        }
        return ArgumentParse.ok(values);
    }

    static String usage(Prompt prompt, String command) {
        List<PromptArgument> args = prompt.arguments() == null ? List.of() : prompt.arguments();
        String formatted = args.stream()
                .map(argument -> Boolean.TRUE.equals(argument.required())
                        ? "<" + argument.name() + ">"
                        : "[" + argument.name() + "]")
                .collect(Collectors.joining(" "));
        return formatted.isEmpty() ? command : command + " " + formatted;
    }
}
