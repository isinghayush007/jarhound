package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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

/** Reads the coordinates from a pom.xml, rejecting doctypes so a pom cannot load external entities. */
final class PomReader {

    private PomReader() {
    }

    /** Reads groupId, artifactId and version from a pom.xml, taking groupId and version from its parent when missing. */
    static Coordinates read(Path pom) throws PomException {
        return readStructure(pom).coordinates();
    }

    /** Reads the coordinates, the parent coordinates and the module names a pom.xml declares. */
    static Structure readStructure(Path pom) throws PomException {
        try {
            Document document = newDocumentBuilder().parse(pom.toFile());
            Element project = document.getDocumentElement();
            if (!"project".equals(localName(project))) {
                throw new PomException("Root element is not <project>");
            }

            Element parent = child(project, "parent");
            String parentGroupId = parent == null ? null : text(parent, "groupId");
            String parentArtifactId = parent == null ? null : text(parent, "artifactId");
            String parentVersion = parent == null ? null : text(parent, "version");
            Coordinates parentCoordinates = parentGroupId != null && parentArtifactId != null && parentVersion != null
                    ? new Coordinates(parentGroupId, parentArtifactId, parentVersion)
                    : null;
            String groupId = firstNonNull(text(project, "groupId"), parentGroupId);
            String artifactId = text(project, "artifactId");
            String version = firstNonNull(text(project, "version"), parentVersion);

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
                throw new PomException("pom.xml is missing " + String.join(", ", missing));
            }
            List<String> modules = new ArrayList<>();
            collectModules(project, modules);
            return new Structure(new Coordinates(groupId, artifactId, version), parentCoordinates, List.copyOf(modules));
        } catch (SAXException e) {
            throw new PomException("Invalid pom.xml: " + message(e));
        } catch (IOException e) {
            throw new PomException("Could not read pom.xml: " + message(e));
        } catch (ParserConfigurationException e) {
            throw new PomException("Could not configure the XML parser: " + message(e));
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

    // Collects the module names a pom declares, including those inside profiles.
    private static void collectModules(Element container, List<String> modules) {
        for (Node node = container.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element element)) {
                continue;
            }
            if ("module".equals(localName(element))) {
                String name = element.getTextContent() == null ? "" : element.getTextContent().trim();
                if (!name.isEmpty() && !modules.contains(name)) {
                    modules.add(name);
                }
            } else {
                collectModules(element, modules);
            }
        }
    }

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(localName(element))) {
                return element;
            }
        }
        return null;
    }

    /** Returns the trimmed text of a direct child element, or null when it is missing or blank. */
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

    private static String message(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.replaceAll("\\R+", " ").trim();
    }

    record Coordinates(String groupId, String artifactId, String version) {
    }

    record Structure(Coordinates coordinates, Coordinates parent, List<String> modules) {
    }

    /** The pom.xml could not be parsed or lacks coordinates; the message is short and safe to show. */
    static final class PomException extends Exception {

        PomException(String message) {
            super(message);
        }
    }
}
