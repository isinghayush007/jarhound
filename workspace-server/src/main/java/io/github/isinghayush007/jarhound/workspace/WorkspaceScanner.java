package io.github.isinghayush007.jarhound.workspace;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    ScanResult scan() throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("Workspace folder is not available: " + root);
        }
        Path realRoot = root.toRealPath();
        var services = new ArrayList<ServiceInfo>();
        var problems = new ArrayList<Problem>();
        walk(realRoot, realRoot, realRoot.relativize(realRoot), new HashSet<>(), services, problems);
        services.sort(Comparator.comparing(ServiceInfo::path));
        problems.sort(Comparator.comparing(Problem::path));
        return new ScanResult(List.copyOf(services), List.copyOf(problems));
    }

    private void walk(
            Path realRoot,
            Path directory,
            Path relative,
            Set<Path> visited,
            List<ServiceInfo> services,
            List<Problem> problems) {
        if (!visited.add(directory)) {
            return;
        }
        Path pom = directory.resolve(POM);
        if (Files.isRegularFile(pom)) {
            readPom(realRoot, directory, relative, pom, services, problems);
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
            if (name.startsWith(".") || !Files.isDirectory(child)) {
                continue;
            }
            Path realChild;
            try {
                realChild = child.toRealPath();
            } catch (IOException e) {
                continue;
            }
            if (!realChild.startsWith(realRoot)) {
                continue;
            }
            walk(realRoot, realChild, relative.resolve(name), visited, services, problems);
        }
    }

    private void readPom(
            Path realRoot,
            Path directory,
            Path relative,
            Path pom,
            List<ServiceInfo> services,
            List<Problem> problems) {
        Path realPom;
        try {
            realPom = pom.toRealPath();
        } catch (IOException e) {
            problems.add(new Problem(displayPath(relative.resolve(POM)), "Could not read pom.xml: " + message(e)));
            return;
        }
        if (!realPom.startsWith(realRoot)) {
            problems.add(new Problem(displayPath(relative.resolve(POM)), "pom.xml points outside the workspace folder"));
            return;
        }

        String pomPath = displayPath(relative.resolve(POM));
        try {
            Document document = newDocumentBuilder().parse(realPom.toFile());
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
                    serviceName(realRoot, relative), displayPath(relative), groupId, artifactId, version));
        } catch (SAXException e) {
            problems.add(new Problem(pomPath, "Invalid pom.xml: " + message(e)));
        } catch (IOException e) {
            problems.add(new Problem(pomPath, "Could not read pom.xml: " + message(e)));
        } catch (ParserConfigurationException e) {
            problems.add(new Problem(pomPath, "Could not configure the XML parser: " + message(e)));
        }
    }

    private static DocumentBuilder newDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> {
            throw new SAXException("External entities are not allowed");
        });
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

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(localName(element))) {
                return element;
            }
        }
        return null;
    }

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

    private static String serviceName(Path realRoot, Path relative) {
        Path fileName = relative.getFileName();
        if (fileName != null) {
            return fileName.toString();
        }
        Path rootName = realRoot.getFileName();
        return rootName != null ? rootName.toString() : realRoot.toString();
    }

    private static String displayPath(Path relative) {
        if (relative.toString().isEmpty()) {
            return ".";
        }
        return relative.toString().replace(File.separatorChar, '/');
    }

    private static String message(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.replaceAll("\\R+", " ").trim();
    }

    record ServiceInfo(String name, String path, String groupId, String artifactId, String version) {

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("path", path);
            map.put("groupId", groupId);
            map.put("artifactId", artifactId);
            map.put("version", version);
            return map;
        }
    }

    record Problem(String path, String message) {

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("path", path);
            map.put("message", message);
            return map;
        }
    }

    record ScanResult(List<ServiceInfo> services, List<Problem> problems) {

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("services", services.stream().map(ServiceInfo::toMap).toList());
            map.put("problems", problems.stream().map(Problem::toMap).toList());
            return map;
        }
    }
}
