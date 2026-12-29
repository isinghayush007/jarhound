package io.github.isinghayush007.jarhound.advisory;

import java.util.Optional;

/** Parses and validates vulns://{group}/{artifact}/{version} resource URIs. */
final class VulnsUri {

    static final String PREFIX = "vulns://";

    private VulnsUri() {
    }

    record Coordinates(String group, String artifact, String version) {

        String packageName() {
            return group + ":" + artifact;
        }
    }

    /** Returns the coordinates of a vulns URI, or throws IllegalArgumentException with the reason it is not valid. */
    static Coordinates parse(String uri) {
        if (uri == null || !uri.startsWith(PREFIX)) {
            throw new IllegalArgumentException("use vulns://<group>/<artifact>/<version>.");
        }
        String rest = uri.substring(PREFIX.length());
        if (rest.indexOf('%') >= 0) {
            throw new IllegalArgumentException("do not percent-encode the coordinates; write the plain group, artifact and "
                    + "version exactly as they are.");
        }
        String[] parts = rest.split("/", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new IllegalArgumentException("use vulns://<group>/<artifact>/<version> with exactly three plain parts.");
        }
        try {
            // Maven coordinates and versions keep their exact case: xerces:xercesImpl and 7.1.0-RC2 are real names.
            ToolInput.requirePackageParts(parts[0], parts[1]);
            ToolInput.requireVersion(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        return new Coordinates(parts[0], parts[1], parts[2]);
    }

    /** Returns the coordinates when the URI is a valid vulns URI, or empty for any other URI. */
    static Optional<Coordinates> find(String uri) {
        try {
            return Optional.of(parse(uri));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
