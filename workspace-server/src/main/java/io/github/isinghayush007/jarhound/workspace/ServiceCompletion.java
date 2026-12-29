package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CompleteRequest;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult.Completion;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/** Completes the service argument of the prompt and resource templates from the workspace services. */
final class ServiceCompletion {

    private static final int MAX_VALUES = 100;

    private ServiceCompletion() {
    }

    /** Returns up to 100 service names starting with the typed value, ignoring case, with the full match count. */
    static CompleteResult complete(WorkspaceScanner scanner, CompleteRequest request) {
        List<String> names;
        try {
            names = scanner.scan().services().stream()
                    .map(ServiceInfo::name)
                    .distinct()
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not read the workspace folder: " + e.getMessage());
        }
        String typed = request.argument().value().toLowerCase(Locale.ROOT);
        List<String> matches = names.stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed))
                .toList();
        List<String> values = matches.size() > MAX_VALUES ? matches.subList(0, MAX_VALUES) : matches;
        return CompleteResult.of(new Completion(List.copyOf(values), matches.size(), matches.size() > MAX_VALUES));
    }
}
