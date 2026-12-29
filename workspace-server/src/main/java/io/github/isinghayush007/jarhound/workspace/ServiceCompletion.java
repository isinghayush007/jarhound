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
import java.util.Map;
import java.util.stream.Collectors;

/** Completes the service argument of the prompt and resource templates from the workspace services. */
final class ServiceCompletion {

    private static final int MAX_VALUES = 100;

    private ServiceCompletion() {
    }

    /** Returns up to 100 usable service values starting with the typed value, ignoring case, with the full match count. */
    static CompleteResult complete(WorkspaceScanner scanner, CompleteRequest request) {
        List<ServiceInfo> services;
        try {
            services = scanner.scan().services();
        } catch (IOException e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not read the workspace folder: " + e.getMessage());
        }
        Map<String, Long> nameCounts = services.stream()
                .collect(Collectors.groupingBy(ServiceInfo::name, Collectors.counting()));
        String typed = request.argument().value().toLowerCase(Locale.ROOT);
        List<String> matches = services.stream()
                .filter(service -> startsWith(service.name(), typed) || startsWith(service.path(), typed))
                .map(service -> nameCounts.get(service.name()) == 1 ? service.name() : service.path())
                .distinct()
                .sorted()
                .toList();
        List<String> values = matches.size() > MAX_VALUES ? matches.subList(0, MAX_VALUES) : matches;
        return CompleteResult.of(new Completion(List.copyOf(values), matches.size(), matches.size() > MAX_VALUES));
    }

    private static boolean startsWith(String value, String typed) {
        return value.toLowerCase(Locale.ROOT).startsWith(typed);
    }
}
