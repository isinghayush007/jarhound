package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Understands one typed line: an exit, help, a prompt command, or a question with @resource references. */
final class TypedLine {

    private static final String TOKEN_START = "([{<\"'`:;,";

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
        String rest = trimmed.substring(1);
        int split = 0;
        while (split < rest.length() && !Character.isWhitespace(rest.charAt(split))) {
            split++;
        }
        String command = rest.substring(0, split);
        String argumentText = rest.substring(split).strip();
        int colon = command.indexOf(':');
        if (colon < 0) {
            return new PromptCommand(null, command, argumentText);
        }
        return new PromptCommand(command.substring(0, colon), command.substring(colon + 1), argumentText);
    }

    // Finds @uri tokens that start a word and look like a URI; email addresses and bare @ words stay text.
    private static Question parseQuestion(String line) {
        List<ResourceRef> resources = new ArrayList<>();
        int index = 0;
        while (index < line.length()) {
            int at = line.indexOf('@', index);
            if (at < 0) {
                break;
            }
            char before = at == 0 ? ' ' : line.charAt(at - 1);
            if (!isTokenStart(before)) {
                index = at + 1;
                continue;
            }
            int end = at + 1;
            while (end < line.length() && !Character.isWhitespace(line.charAt(end))) {
                end++;
            }
            String token = stripTrailingPunctuation(line.substring(at + 1, end));
            ResourceRef reference = toResourceRef(token);
            if (reference != null) {
                resources.add(reference);
            }
            index = end;
        }
        return new Question(line, List.copyOf(resources));
    }

    private static boolean isTokenStart(char character) {
        return Character.isWhitespace(character) || TOKEN_START.indexOf(character) >= 0;
    }

    // Drops punctuation that ends a sentence, such as the full stop in "see @repo://x/pom.xml.".
    private static String stripTrailingPunctuation(String token) {
        int end = token.length();
        while (end > 0 && ".,;:!?'\"`)]}>".indexOf(token.charAt(end - 1)) >= 0) {
            end--;
        }
        return token.substring(0, end);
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
     * and an unquoted last argument takes the rest of the line. Returns the first problem, if any.
     */
    static ArgumentParse parseArguments(String argumentText, List<PromptArgument> definitions) {
        List<PromptArgument> args = definitions == null ? List.of() : definitions;
        String text = argumentText == null ? "" : argumentText.strip();
        if (args.isEmpty()) {
            return text.isEmpty() ? ArgumentParse.ok(Map.of()) : ArgumentParse.error("too many arguments");
        }
        Map<String, String> values = new LinkedHashMap<>();
        int position = 0;
        int length = text.length();
        for (int index = 0; index < args.size() && position < length; index++) {
            while (position < length && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
            if (position >= length) {
                break;
            }
            boolean last = index == args.size() - 1;
            String value;
            if (text.charAt(position) == '"') {
                int close = text.indexOf('"', position + 1);
                if (close < 0) {
                    return ArgumentParse.error("unclosed quote");
                }
                value = text.substring(position + 1, close);
                position = close + 1;
                if (last) {
                    while (position < length && Character.isWhitespace(text.charAt(position))) {
                        position++;
                    }
                    if (position < length) {
                        return ArgumentParse.error("too many arguments");
                    }
                } else if (position < length && !Character.isWhitespace(text.charAt(position))) {
                    return ArgumentParse.error("unexpected text after the closing quote");
                }
            } else if (last) {
                value = text.substring(position).strip();
                position = length;
            } else {
                int end = position;
                while (end < length && !Character.isWhitespace(text.charAt(end))) {
                    end++;
                }
                value = text.substring(position, end);
                position = end;
            }
            values.put(args.get(index).name(), value);
        }
        while (position < length && Character.isWhitespace(text.charAt(position))) {
            position++;
        }
        if (position < length) {
            return ArgumentParse.error("too many arguments");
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
