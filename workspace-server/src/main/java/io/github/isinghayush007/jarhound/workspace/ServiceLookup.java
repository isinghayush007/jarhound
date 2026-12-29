package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import java.util.List;
import java.util.stream.Collectors;

/** Finds one service in a scan result by its name or path, with a message that names the services that exist. */
final class ServiceLookup {

    private ServiceLookup() {
    }

    /** Returns the single service with this name or path, or throws {@link UnknownService} saying what is known. */
    static ServiceInfo resolve(ScanResult scan, String requested) {
        List<ServiceInfo> matches = scan.services().stream()
                .filter(service -> service.name().equals(requested) || service.path().equals(requested))
                .toList();
        if (matches.isEmpty()) {
            String names = scan.services().stream()
                    .map(ServiceInfo::name)
                    .distinct()
                    .sorted()
                    .collect(Collectors.joining(", "));
            throw new UnknownService("Unknown service \"" + requested + "\". Known services: "
                    + (names.isEmpty() ? "(none)" : names));
        }
        if (matches.size() > 1) {
            throw new UnknownService("Service \"" + requested + "\" matches more than one service: "
                    + matches.stream().map(ServiceInfo::path).collect(Collectors.joining(", ")));
        }
        return matches.get(0);
    }

    /** The requested service does not exist, or its name matches more than one service. */
    static final class UnknownService extends RuntimeException {

        UnknownService(String message) {
            super(message);
        }
    }
}
