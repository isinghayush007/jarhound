package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.io.StringReader;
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
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/** Reads the coordinates from a pom.xml, rejecting doctypes so a pom cannot load external entities. */
final class PomReader {

    private PomReader() {
    }

    /** Reads groupId, artifactId and version from a pom.xml, taking groupId and version from its parent when missing. */
    static Coordinates read(Path pom) throws PomException {
        try {
            Document document = newDocumentBuilder().parse(pom.toFile());
            Element project = document.getDocumentElement();
            if (!"project".equals(localName(project))) {
                throw new PomException("Root element is not <project>");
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
                throw new PomException("pom.xml is missing " + String.join(", ", missing));
            }
            return new Coordinates(groupId, artifactId, version);
        } catch (SAXException e) {
            throw new PomException("Invalid pom.xml: " + message(e));
        } catch (IOException e) {
            throw new PomException("Could not read pom.xml: " + message(e));
        } catch (ParserConfigurationException e) {
            throw new PomException("Could not configure the XML parser: " + message(e));
        }
    }

    /** Parses a pom.xml from its text with the same secure parser settings as {@link #read(Path)}. */
    static Document parseText(String xml) throws PomException {
        try {
            return newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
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

    /** The pom.xml could not be parsed or lacks coordinates; the message is short and safe to show. */
    static final class PomException extends Exception {

        PomException(String message) {
            super(message);
        }
    }
}
