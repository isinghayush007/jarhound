package io.github.isinghayush007.jarhound.workspace;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/** Finds the Maven services under a folder and reads their coordinates from each top-most pom.xml. */
final class WorkspaceScanner {

    private static final String POM = "pom.xml";

    private final Path root;

    WorkspaceScanner(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** Finds every service and problem under the workspace root and returns both sorted by path. */
    ScanResult scan() throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("Workspace folder is not available: " + root);
        }
        var services = new ArrayList<ServiceInfo>();
        var problems = new ArrayList<Problem>();
        walk(root, root.relativize(root), services, problems);
        services.sort(Comparator.comparing(ServiceInfo::path));
        problems.sort(Comparator.comparing(Problem::path));
        return new ScanResult(List.copyOf(services), List.copyOf(problems));
    }

    /** Works out the folder of a service found by a previous scan, relative to the workspace root. */
    Path directory(ServiceInfo service) {
        return root.resolve(service.path()).normalize();
    }

    /** Records a pom.xml in this folder as a service, or else visits its non-hidden child folders. */
    private void walk(Path directory, Path relative, List<ServiceInfo> services, List<Problem> problems) {
        Path pom = directory.resolve(POM);
        String pomPath = displayPath(relative.resolve(POM));
        if (Files.isSymbolicLink(pom)) {
            problems.add(new Problem(pomPath, "pom.xml is a symbolic link"));
            return;
        }
        if (Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            readPom(directory, relative, pom, services, problems);
            return;
        }

        List<Path> children;
        try (Stream<Path> stream = Files.list(directory)) {
            children = stream.sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException e) {
            problems.add(new Problem(displayPath(relative), "Could not read directory: " + message(e)));
            return;
        }

        for (Path child : children) {
            String name = child.getFileName().toString();
            if (name.startsWith(".") || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            walk(child, relative.resolve(name), services, problems);
        }
    }

    /** Reads a pom.xml's coordinates into a service or a problem, taking groupId and version from the parent. */
    private void readPom(
            Path directory, Path relative, Path pom, List<ServiceInfo> services, List<Problem> problems) {
        String pomPath = displayPath(relative.resolve(POM));
        try {
            Document document = newDocumentBuilder().parse(pom.toFile());
            Element project = document.getDocumentElement();
            if (!"project".equals(localName(project))) {
                problems.add(new Problem(pomPath, "Root element is not <project>"));
                return;
            }

            Element parent = child(project, "parent");
            String groupId = firstNonNull(text(project, "groupId"), parent == null ? null : text(parent, "groupId"));
            String artifactId = text(project, "artifactId");
            String version = firstNonNull(text(project, "version"), parent == null ? null : text(parent, "version"));

            List<String> missing = new ArrayList<>();
            if (groupId == null) {
                missing.add("groupId");
            }
            if (artifactId == null) {
                missing.add("artifactId");
            }
            if (version == null) {
                missing.add("version");
            }
            if (!missing.isEmpty()) {
                problems.add(new Problem(pomPath, "pom.xml is missing " + String.join(", ", missing)));
                return;
            }

            services.add(new ServiceInfo(
                    serviceName(relative), displayPath(relative), groupId, artifactId, version));
        } catch (SAXException e) {
            problems.add(new Problem(pomPath, "Invalid pom.xml: " + message(e)));
        } catch (IOException e) {
            problems.add(new Problem(pomPath, "Could not read pom.xml: " + message(e)));
        } catch (ParserConfigurationException e) {
            problems.add(new Problem(pomPath, "Could not configure the XML parser: " + message(e)));
        }
    }

    /** Builds a namespace-aware XML parser that rejects doctypes, so a pom cannot load external entities. */
    private static DocumentBuilder newDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new ErrorHandler() {
            @Override
            public void warning(SAXParseException exception) {
                // Warnings do not make a pom unreadable.
            }

            @Override
            public void error(SAXParseException exception) throws SAXException {
                throw exception;
            }

            @Override
            public void fatalError(SAXParseException exception) throws SAXException {
                throw exception;
            }
        });
        return builder;
    }

    /** Returns the first direct child element with the given local name, or null. */
    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(localName(element))) {
                return element;
            }
        }
        return null;
    }

    /** Returns the trimmed text of a child element, or null when it is missing or blank. */
    private static String text(Element parent, String name) {
        Element element = child(parent, name);
        if (element == null) {
            return null;
        }
        String value = element.getTextContent();
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String localName(Element element) {
        String local = element.getLocalName();
        return local != null ? local : element.getNodeName();
    }

    private static String firstNonNull(String first, String second) {
        return first != null ? first : second;
    }

    /** Names a service after its folder, or after the workspace root when the pom sits at the root. */
    private String serviceName(Path relative) {
        return ".".equals(displayPath(relative)) ? rootName() : relative.getFileName().toString();
    }

    private String rootName() {
        Path fileName = root.getFileName();
        return fileName != null && !fileName.toString().isEmpty() ? fileName.toString() : root.toString();
    }

    /** Returns a display path with forward slashes, using '.' for the root itself. */
    private static String displayPath(Path relative) {
        if (relative.toString().isEmpty()) {
            return ".";
        }
        return relative.toString().replace(File.separatorChar, '/');
    }

    /** Turns an exception message into one line, falling back to its class name when there is none. */
    private static String message(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.replaceAll("\\R+", " ").trim();
    }

    record ServiceInfo(String name, String path, String groupId, String artifactId, String version) {
    }

    record Problem(String path, String message) {
    }

    record ScanResult(List<ServiceInfo> services, List<Problem> problems) {
    }
}
