package io.github.isinghayush007.jarhound.advisory;

import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult.Completion;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Keeps a small bounded history of the coordinates and advisory ids this server was asked about, for completion. */
@Component
final class RecentQueries {

    static final int MAX_VALUES = 100;

    private final Set<String> groups = new LinkedHashSet<>();
    private final Set<String> artifacts = new LinkedHashSet<>();
    private final Set<String> ids = new LinkedHashSet<>();

    synchronized void recordPackage(String packageName) {
        String[] parts = packageName.split(":", 2);
        if (parts.length == 2) {
            add(groups, parts[0].toLowerCase(Locale.ROOT));
            add(artifacts, parts[1].toLowerCase(Locale.ROOT));
        }
    }

    synchronized void recordAdvisoryId(String id) {
        if (id == null) {
            return;
        }
        try {
            ToolInput.requireAdvisoryId(id);
        } catch (IllegalArgumentException e) {
            // Only canonical ids can be completed into advisory://{id}.
            return;
        }
        add(ids, id);
    }

    synchronized List<String> groups() {
        return List.copyOf(groups);
    }

    synchronized List<String> artifacts() {
        return List.copyOf(artifacts);
    }

    synchronized List<String> ids() {
        return List.copyOf(ids);
    }

    private static void add(Set<String> values, String value) {
        values.remove(value);
        values.add(value);
        if (values.size() > MAX_VALUES) {
            values.remove(values.iterator().next());
        }
    }

    /** Returns up to 100 values starting with the typed text, ignoring case, with the full match count. */
    static CompleteResult complete(Collection<String> values, String typed) {
        String prefix = typed == null ? "" : typed.toLowerCase(Locale.ROOT);
        List<String> matches = values.stream()
                .filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix))
                .distinct()
                .sorted()
                .toList();
        List<String> page = matches.size() > MAX_VALUES ? matches.subList(0, MAX_VALUES) : matches;
        return CompleteResult.of(new Completion(List.copyOf(page), matches.size(), matches.size() > MAX_VALUES));
    }
}
