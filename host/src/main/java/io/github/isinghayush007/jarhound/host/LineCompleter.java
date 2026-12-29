package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptReference;
import io.modelcontextprotocol.modern.McpSchema.ResourceReference;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.CompletingParsedLine;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;
import org.jline.reader.Parser;
import org.jline.reader.impl.DefaultParser;

/** Completes prompt commands, prompt arguments and resource URIs for the interactive prompt line. */
final class LineCompleter implements Completer, Parser {

    static final long TIMEOUT_MS = 1000;
    private static final Pattern TEMPLATE_VARIABLE = Pattern.compile("\\{([A-Za-z0-9_]+)\\}");
    private static final String AT_DELIMITERS = "([{<\"'`:;,";
    private static final Parser PARSER =
            new DefaultParser().quoteChars(new char[] {'"'}).escapeChars(new char[0]);

    private final ServerConnections servers;
    private final ServerCatalog catalog;
    private final DiagnosticLogger logger;

    LineCompleter(ServerConnections servers, ServerCatalog catalog, DiagnosticLogger logger) {
        this.servers = servers;
        this.catalog = catalog;
        this.logger = logger;
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        for (Chosen chosen : candidates(line.line(), line.cursor())) {
            candidates.add(new Candidate(chosen.value(), chosen.value(), null, null, null, null, chosen.complete()));
        }
    }

    @Override
    public ParsedLine parse(String line, int cursor, ParseContext context) {
        int position = Math.max(0, Math.min(cursor, line.length()));
        return new QuotedLine(PARSER.parse(line, position, context));
    }

    /** Returns the completions for the text before the cursor, bounded in time and without throwing. */
    List<Chosen> candidates(String line, int cursor) {
        ParsedLine parsed = parse(line, cursor, ParseContext.COMPLETE);
        boolean command = parsed.line().stripLeading().startsWith("/");
        if (!command && resourceStart(parsed.word()) < 0) {
            return List.of();
        }
        DiagnosticContext diagnostics = new DiagnosticContext();
        diagnostics.add("phase", "completion");
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Future<List<Chosen>> future = executor.submit(() -> complete(parsed, command, diagnostics));
        try {
            return future.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            diagnostics.fail(new LlmException("Completion timed out after " + TIMEOUT_MS + " ms."));
            return List.of();
        } catch (ExecutionException e) {
            diagnostics.fail(e.getCause());
            return List.of();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return List.of();
        } finally {
            executor.shutdownNow();
            logger.log(diagnostics);
        }
    }

    private List<Chosen> complete(ParsedLine parsed, boolean command, DiagnosticContext diagnostics) {
        if (command && parsed.wordIndex() == 0) {
            return completePromptName(parsed, diagnostics);
        }
        if (command) {
            return completePromptArgument(parsed, diagnostics);
        }
        return completeResource(parsed, diagnostics);
    }

    private List<Chosen> completePromptName(ParsedLine parsed, DiagnosticContext diagnostics) {
        List<ServerCatalog.PromptChoice> prompts = catalog.prompts(diagnostics);
        Map<String, Long> nameCounts = prompts.stream()
                .collect(Collectors.groupingBy(choice -> choice.prompt().name(), Collectors.counting()));
        String word = parsed.word();
        String command = word.substring(1);
        int colon = command.indexOf(':');
        String hint = colon >= 0 ? command.substring(0, colon) : null;
        List<Chosen> result = new ArrayList<>();
        for (ServerCatalog.PromptChoice choice : prompts) {
            if (hint != null && !choice.server().equals(hint)) {
                continue;
            }
            String name = choice.prompt().name();
            String candidate = hint != null
                    ? "/" + hint + ":" + name
                    : nameCounts.get(name) == 1 ? "/" + name : "/" + choice.server() + ":" + name;
            add(result, candidate, true, word);
        }
        return result;
    }

    private List<Chosen> completePromptArgument(ParsedLine parsed, DiagnosticContext diagnostics) {
        String command = parsed.words().get(0).substring(1);
        int colon = command.indexOf(':');
        String server = colon >= 0 ? command.substring(0, colon) : null;
        String name = colon >= 0 ? command.substring(colon + 1) : command;
        List<ServerCatalog.PromptChoice> prompts = catalog.prompts(diagnostics);
        List<ServerCatalog.PromptChoice> matches = prompts.stream()
                .filter(choice -> (server == null || choice.server().equals(server))
                        && choice.prompt().name().equals(name))
                .toList();
        if (matches.size() != 1) {
            return List.of();
        }
        ServerCatalog.PromptChoice choice = matches.get(0);
        Prompt prompt = choice.prompt();
        List<PromptArgument> arguments = prompt.arguments() == null ? List.of() : prompt.arguments();
        int index = parsed.wordIndex() - 1;
        if (index < 0 || index >= arguments.size()) {
            return List.of();
        }
        Map<String, String> context = new LinkedHashMap<>();
        for (int i = 0; i < index; i++) {
            context.put(arguments.get(i).name(), parsed.words().get(i + 1));
        }
        CompleteResult completion = servers.complete(
                choice.server(),
                new PromptReference(prompt.name()),
                arguments.get(index).name(),
                parsed.word(),
                context,
                diagnostics);
        List<Chosen> result = new ArrayList<>();
        for (String value : completionValues(completion)) {
            if (!value.contains("\"")) {
                add(result, value, true, parsed.word());
            }
        }
        return result;
    }

    // Completes listed resource URIs and template variables, one template variable at a time.
    private List<Chosen> completeResource(ParsedLine parsed, DiagnosticContext diagnostics) {
        String word = parsed.word();
        int at = resourceStart(word);
        String beforeAt = word.substring(0, at);
        String token = word.substring(at + 1);
        int colon = token.indexOf(':');
        String hint = colon > 0 && !token.startsWith("//", colon + 1) ? token.substring(0, colon) : null;
        String uriTyped = hint != null ? token.substring(colon + 1) : token;
        String tokenPrefix = beforeAt + "@" + (hint != null ? hint + ":" : "");
        List<Chosen> result = new ArrayList<>();
        List<TemplateMatch> variableMatches = new ArrayList<>();
        List<TemplateMatch> literalMatches = new ArrayList<>();
        for (ServerCatalog.TemplateChoice choice : catalog.templates(diagnostics)) {
            if (hint != null && !choice.server().equals(hint)) {
                continue;
            }
            String template = choice.template().uriTemplate();
            if (template == null) {
                continue;
            }
            TemplateMatch match = matchTemplate(uriTyped, choice, parseTemplate(template));
            if (match != null) {
                (match.variable() != null ? variableMatches : literalMatches).add(match);
            }
        }
        if (!variableMatches.isEmpty()) {
            String continuation = commonPrefix(
                    variableMatches.stream().map(TemplateMatch::nextLiteral).toList());
            for (TemplateMatch match : variableMatches) {
                CompleteResult completion = servers.complete(
                        match.choice().server(),
                        new ResourceReference(match.choice().template().uriTemplate()),
                        match.variable(),
                        match.value(),
                        match.context(),
                        diagnostics);
                String prefix = tokenPrefix + uriTyped.substring(0, match.variableStart());
                boolean complete = match.finished() && continuation.equals(match.nextLiteral());
                for (String value : completionValues(completion)) {
                    add(result, prefix + encodeUri(value) + continuation, complete, word);
                }
            }
        }
        for (TemplateMatch match : literalMatches) {
            add(result, tokenPrefix + match.literalUri(), true, word);
        }
        for (ServerCatalog.ResourceChoice choice : catalog.resources(diagnostics)) {
            if (hint != null && !choice.server().equals(hint)) {
                continue;
            }
            if (choice.resource().uri() == null) {
                continue;
            }
            String candidate = tokenPrefix + choice.resource().uri();
            boolean coveredByTemplate = result.stream()
                    .anyMatch(chosen -> !chosen.complete() && candidate.startsWith(chosen.value()));
            if (!coveredByTemplate) {
                add(result, candidate, true, word);
            }
        }
        return result;
    }

    // Finds the @ that starts the resource token, or -1 when the current word is not a resource reference.
    private static int resourceStart(String word) {
        int at = -1;
        for (int index = 0; index < word.length(); index++) {
            char previous = index > 0 ? word.charAt(index - 1) : ' ';
            if (word.charAt(index) == '@'
                    && (Character.isWhitespace(previous) || AT_DELIMITERS.indexOf(previous) >= 0)) {
                at = index;
            }
        }
        return at;
    }

    // Keeps a suggestion only when it starts with the typed word and has no control characters.
    private static void add(List<Chosen> result, String raw, boolean complete, String word) {
        String cleaned = Terminal.visible(raw);
        if (cleaned.isBlank() || !cleaned.regionMatches(true, 0, word, 0, word.length())) {
            return;
        }
        for (int i = 0; i < result.size(); i++) {
            if (result.get(i).value().equals(cleaned)) {
                if (complete && !result.get(i).complete()) {
                    result.set(i, new Chosen(cleaned, true));
                }
                return;
            }
        }
        result.add(new Chosen(cleaned, complete));
    }

    private static List<String> completionValues(CompleteResult result) {
        if (result == null || result.completion() == null || result.completion().values() == null) {
            return List.of();
        }
        return result.completion().values().stream()
                .filter(value -> value != null && !value.isBlank())
                .toList();
    }

    // Matches the typed URI against one template, returning where the user is in its variables or literals.
    private static TemplateMatch matchTemplate(String uri, ServerCatalog.TemplateChoice choice, List<Part> parts) {
        Map<String, String> values = new LinkedHashMap<>();
        int position = 0;
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            if (!part.variable()) {
                String literal = part.text();
                int matched = 0;
                while (matched < literal.length()
                        && position + matched < uri.length()
                        && uri.charAt(position + matched) == literal.charAt(matched)) {
                    matched++;
                }
                if (matched == literal.length()) {
                    position += matched;
                    continue;
                }
                if (position + matched == uri.length()
                        && parts.subList(index + 1, parts.size()).stream().noneMatch(Part::variable)) {
                    StringBuilder full = new StringBuilder(uri).append(literal.substring(matched));
                    parts.subList(index + 1, parts.size()).forEach(rest -> full.append(rest.text()));
                    return TemplateMatch.literal(choice, full.toString());
                }
                return null;
            }
            String variable = part.text();
            boolean nextIsLiteral = index + 1 < parts.size() && !parts.get(index + 1).variable();
            String nextLiteral = nextIsLiteral ? parts.get(index + 1).text() : "";
            boolean finished = !nextIsLiteral || index + 2 == parts.size();
            if (position == uri.length()) {
                return TemplateMatch.variable(choice, variable, "", position, values, nextLiteral, finished);
            }
            if (!nextIsLiteral) {
                return TemplateMatch.variable(
                        choice, variable, decode(uri.substring(position)), position, values, "", true);
            }
            int delimiter = uri.indexOf(nextLiteral.charAt(0), position);
            if (delimiter < 0) {
                return TemplateMatch.variable(
                        choice, variable, decode(uri.substring(position)), position, values, nextLiteral, finished);
            }
            values.put(variable, decode(uri.substring(position, delimiter)));
            position = delimiter;
        }
        return null;
    }

    private static List<Part> parseTemplate(String template) {
        List<Part> parts = new ArrayList<>();
        Matcher matcher = TEMPLATE_VARIABLE.matcher(template);
        int index = 0;
        while (matcher.find()) {
            if (matcher.start() > index) {
                parts.add(new Part(false, template.substring(index, matcher.start())));
            }
            parts.add(new Part(true, matcher.group(1)));
            index = matcher.end();
        }
        if (index < template.length()) {
            parts.add(new Part(false, template.substring(index)));
        }
        return parts;
    }

    private static String commonPrefix(List<String> texts) {
        String prefix = texts.isEmpty() ? "" : texts.get(0);
        for (String text : texts) {
            int length = 0;
            while (length < prefix.length() && length < text.length() && prefix.charAt(length) == text.charAt(length)) {
                length++;
            }
            prefix = prefix.substring(0, length);
        }
        return prefix;
    }

    private static String encodeUri(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    record Chosen(String value, boolean complete) {}

    private record Part(boolean variable, String text) {}

    private record TemplateMatch(
            ServerCatalog.TemplateChoice choice, String variable, String value, int variableStart,
            Map<String, String> context, String nextLiteral, boolean finished, String literalUri) {

        static TemplateMatch variable(
                ServerCatalog.TemplateChoice choice, String variable, String value, int variableStart,
                Map<String, String> context, String nextLiteral, boolean finished) {
            return new TemplateMatch(choice, variable, value, variableStart, Map.copyOf(context), nextLiteral, finished, null);
        }

        static TemplateMatch literal(ServerCatalog.TemplateChoice choice, String uri) {
            return new TemplateMatch(choice, null, null, 0, Map.of(), "", false, uri);
        }
    }

    // DefaultParser splits and quotes like a shell; this adjusts quoting to the double quotes TypedLine accepts.
    private static final class QuotedLine implements CompletingParsedLine {
        private final ParsedLine parsed;
        private final CompletingParsedLine raw;
        private final boolean argument;
        private final boolean quoted;

        QuotedLine(ParsedLine parsed) {
            this.parsed = parsed;
            this.raw = (CompletingParsedLine) parsed;
            String line = parsed.line();
            this.argument = line.stripLeading().startsWith("/") && parsed.wordIndex() > 0;
            int start = Math.max(0, parsed.cursor() - raw.rawWordCursor());
            this.quoted = line.startsWith("\"", start);
        }

        @Override
        public String word() {
            return parsed.word();
        }

        @Override
        public int wordCursor() {
            return parsed.wordCursor();
        }

        @Override
        public int wordIndex() {
            return parsed.wordIndex();
        }

        @Override
        public List<String> words() {
            return parsed.words();
        }

        @Override
        public String line() {
            return parsed.line();
        }

        @Override
        public int cursor() {
            return parsed.cursor();
        }

        @Override
        public CharSequence escape(CharSequence candidate, boolean complete) {
            if (!argument || (!quoted && candidate.chars().noneMatch(Character::isWhitespace))) {
                return candidate;
            }
            return complete ? "\"" + candidate + "\"" : "\"" + candidate;
        }

        @Override
        public int rawWordCursor() {
            return raw.rawWordCursor();
        }

        @Override
        public int rawWordLength() {
            return raw.rawWordLength();
        }
    }
}
