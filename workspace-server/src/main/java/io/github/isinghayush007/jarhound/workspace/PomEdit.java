package io.github.isinghayush007.jarhound.workspace;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.xml.stream.Location;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Changes one version in the text of a pom.xml. The JDK's XML reader says where the elements are, and only the
 * characters of the version change, so comments, spacing and line endings stay as they were.
 */
final class PomEdit {

    record Result(String text, String changedIn, List<String> alsoChanges) {
    }

    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^{}]+)}");
    private static final Pattern PLAIN_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");
    private static final Pattern LINE_END = Pattern.compile("\r\n|\r|\n");
    private static final int MAX_PROPERTY_ROUNDS = 5;

    private static final String ENTRY = """
            <dependency>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
            </dependency>
            """;
    private static final String SECTION = """
            <dependencyManagement>
              <dependencies>
            %s  </dependencies>
            </dependencyManagement>
            """;

    private PomEdit() {
    }

    /**
     * Sets the version of a package where the pom declares it: in its own dependency, in dependencyManagement, or in
     * a property. A package without a version in this pom, such as a transitive one, gets a managed entry.
     */
    static Result apply(String text, String pkg, String fromVersion, String newVersion) {
        Element project = parse(text);
        Map<String, String> properties = properties(project);
        List<Element> declarations = declarations(project, pkg, properties);
        if (declarations.stream().anyMatch(entry -> entry.isManaged() && entry.child("version").isEmpty())) {
            throw new EditException("The managed entry for " + pkg
                    + " in <dependencyManagement> has no <version>; add one by hand.");
        }
        List<Element> versions = declarations.stream().flatMap(entry -> entry.all("version")).toList();
        if (versions.isEmpty()) {
            refuseProfiles(project, pkg, properties, null);
            return addManagedEntry(text, project, pkg, newVersion);
        }
        Set<String> values = versions.stream().map(Element::value).collect(Collectors.toCollection(LinkedHashSet::new));
        if (values.size() > 1) {
            throw new EditException("Package " + pkg + " is declared with different versions: "
                    + String.join(", ", values) + ".");
        }
        String value = values.iterator().next();
        Matcher reference = PROPERTY.matcher(value);
        if (!reference.matches()) {
            refuseProfiles(project, pkg, properties, null);
            boolean managedOnly = versions.stream().allMatch(version -> version.parent.isManaged());
            String edited = replace(text, project, versions, "Version " + value, fromVersion, newVersion);
            return new Result(edited, managedOnly ? "dependencyManagement" : "dependency", List.of());
        }
        String property = reference.group(1);
        refuseProfiles(project, pkg, properties, property);
        List<Element> definitions = project.all("properties", property).toList();
        if (definitions.size() != 1) {
            throw new EditException("Property " + value + (definitions.isEmpty()
                    ? " is not defined in this pom.xml (it may be in another file); cannot change it safely."
                    : " is defined more than once in pom.xml."));
        }
        String edited = replace(text, project, definitions, "Property " + value, fromVersion, newVersion);
        return new Result(edited, "property", othersWithVersion(project, value, pkg, properties));
    }

    /** The modules a pom lists, also those in its profiles. */
    static List<String> modules(String text) {
        Element project = parse(text);
        return Stream.concat(project.all("modules", "module"), project.all("profiles", "profile", "modules", "module"))
                .map(Element::value)
                .distinct()
                .toList();
    }

    /** Whether this pom sets the version of a package itself, in a profile or outside. */
    static boolean setsVersion(String text, String pkg) {
        Element project = parse(text);
        Map<String, String> properties = properties(project);
        return Stream.concat(Stream.of(project), project.all("profiles", "profile"))
                .flatMap(container -> declarations(container, pkg, properties).stream())
                .anyMatch(entry -> entry.child("version").isPresent());
    }

    // ---- reading the pom ----

    /** The entries for a package in dependencies and dependencyManagement of a project or profile. */
    private static List<Element> declarations(Element container, String pkg, Map<String, String> properties) {
        Map<Boolean, List<Element>> entries = Stream.concat(
                        container.all("dependencies", "dependency"),
                        container.all("dependencyManagement", "dependencies", "dependency"))
                .filter(entry -> coordinates(entry, properties).equals(pkg)
                        || coordinates(entry, properties).contains("${"))
                .collect(Collectors.partitioningBy(entry -> coordinates(entry, properties).equals(pkg)));
        if (entries.get(true).isEmpty() && !entries.get(false).isEmpty()) {
            throw new EditException("A dependency uses an unresolved property in <groupId> or <artifactId> ("
                    + coordinates(entries.get(false).getFirst(), properties) + "); cannot tell whether it is " + pkg
                    + ", so it cannot be changed safely.");
        }
        return entries.get(true);
    }

    private static void refuseProfiles(Element project, String pkg, Map<String, String> properties, String property) {
        project.all("profiles", "profile").forEach(profile -> {
            if (!declarations(profile, pkg, properties).isEmpty()) {
                throw new EditException("Package " + pkg + " is declared in a profile; cannot change it safely.");
            }
            if (property != null && profile.all("properties", property).findAny().isPresent()) {
                throw new EditException("Property ${" + property
                        + "} is also set in a profile; cannot change it safely.");
            }
        });
    }

    private static List<String> othersWithVersion(
            Element project, String version, String pkg, Map<String, String> properties) {
        return project.withDescendants()
                .filter(element -> element.value("version").equals(version))
                .map(element -> coordinates(element, properties))
                .filter(other -> !other.equals(pkg))
                .distinct()
                .toList();
    }

    private static String coordinates(Element entry, Map<String, String> properties) {
        String coordinates = entry.value("groupId") + ":" + entry.value("artifactId");
        for (int round = 0; round < MAX_PROPERTY_ROUNDS && coordinates.contains("${"); round++) {
            coordinates = PROPERTY.matcher(coordinates).replaceAll(match -> Matcher.quoteReplacement(
                    properties.getOrDefault(match.group(1), match.group())));
        }
        return coordinates;
    }

    /** The pom's own properties, and its coordinates under the names Maven gives them; a parent's fill the gaps. */
    private static Map<String, String> properties(Element project) {
        Map<String, String> properties = new HashMap<>();
        project.all("properties").flatMap(own -> own.children.stream())
                .forEach(property -> properties.put(property.name, property.value()));
        for (String name : List.of("groupId", "artifactId", "version")) {
            Optional<String> parent = project.all("parent", name).map(Element::value).findFirst();
            Optional<String> own = project.child(name).map(Element::value).or(() -> parent);
            for (String prefix : List.of("project.", "pom.")) {
                own.ifPresent(value -> properties.put(prefix + name, value));
                parent.ifPresent(value -> properties.put(prefix + "parent." + name, value));
            }
        }
        return properties;
    }

    // ---- changing the text ----

    private static String replace(
            String text, Element project, List<Element> targets, String what, String fromVersion, String newVersion) {
        String current = targets.getFirst().value();
        if (!PLAIN_VERSION.matcher(current).matches()) {
            throw new EditException(what + " in pom.xml is " + (current.matches(".*[\\[\\](),].*")
                    ? "a version range; cannot change it safely."
                    : "not a plain version."));
        }
        if (!current.equals(fromVersion)) {
            throw new EditException(what + " in pom.xml (" + current + ") does not match the resolved version "
                    + fromVersion + ".");
        }
        StringBuilder edited = new StringBuilder(text);
        // From the last one to the first, so that the positions of the others stay right.
        List<Element> lastFirst = targets.stream()
                .sorted(Comparator.comparingInt((Element target) -> target.content).reversed())
                .toList();
        for (Element target : lastFirst) {
            if (!text.startsWith(">" + target.text + "<", target.content - 1)) {
                throw new EditException("<" + target.name + "> is not plain text in pom.xml; change it by hand.");
            }
            int start = text.indexOf(current, target.content);
            edited.replace(start, start + current.length(), newVersion);
        }
        List<String> expected = project.withDescendants()
                .map(element -> element.path() + "=" + (targets.contains(element) ? newVersion : element.value()))
                .toList();
        if (!outline(parse(edited.toString())).equals(expected)) {
            throw new EditException("The edit would change more than the version; nothing was written.");
        }
        return edited.toString();
    }

    private static Result addManagedEntry(String text, Element project, String pkg, String version) {
        String[] names = pkg.split(":");
        String entry = ENTRY.formatted(names[0], names[1], version);
        String unit = project.children.isEmpty() ? "" : indent(text, project.children.getFirst().start);
        unit = unit.isBlank() && !unit.isEmpty() ? unit : "  ";

        Optional<Element> management = project.child("dependencyManagement");
        String edited;
        if (management.isEmpty()) {
            String section = SECTION.formatted(entry.indent(4));
            Optional<Element> next = project.child("dependencies").or(() -> project.child("build"));
            edited = next.isPresent()
                    ? insert(text, next.get().start, "<" + next.get().name, section, unit, unit)
                    : insert(text, project.close, "</project", section, unit, unit);
        } else {
            Element entries = management.get().child("dependencies")
                    .filter(element -> element.close >= element.content)
                    .orElseThrow(() -> new EditException("The <dependencyManagement> in pom.xml has no <dependencies>, "
                            + "or a self-closing one; add " + pkg + " by hand."));
            String indent = indent(text, entries.start) + unit;
            if (!entries.children.isEmpty()) {
                // Looks like the entries that are already there.
                Element sibling = entries.children.getFirst();
                indent = indent(text, sibling.start);
                String inner = sibling.children.isEmpty() ? "" : indent(text, sibling.children.getFirst().start);
                unit = inner.length() > indent.length() ? inner.substring(indent.length()) : unit;
            }
            edited = insert(text, entries.close, "</dependencies", entry, indent, unit);
        }

        List<String> before = outline(project);
        List<String> after = outline(parse(edited));
        int added = after.size() - before.size();
        int start = 0;
        while (start < before.size() && before.get(start).equals(after.get(start))) {
            start++;
        }
        if (added < 4 || !before.subList(start, before.size()).equals(after.subList(start + added, after.size()))) {
            throw new EditException("The edit would change more than the new entry; nothing was written.");
        }
        return new Result(edited, "dependencyManagement", List.of());
    }

    /** Puts a block on lines of its own before the tag at an offset, with the pom's indentation and line endings. */
    private static String insert(String text, int offset, String tag, String block, String indent, String unit) {
        if (!text.startsWith(tag, offset)) {
            throw new EditException("Could not find " + tag + "> in pom.xml; change it by hand.");
        }
        String lineEnd = lineEnding(text);
        String lines = block.lines()
                .map(line -> indent + unit.repeat((line.length() - line.stripLeading().length()) / 2) + line.strip())
                .collect(Collectors.joining(lineEnd));
        String before = text.substring(0, offset - indent(text, offset).length());
        boolean ownLine = before.isEmpty() || before.endsWith("\n") || before.endsWith("\r");
        return (ownLine ? before : before + lineEnd) + lines + lineEnd + text.substring(before.length());
    }

    private static String lineEnding(String text) {
        return LINE_END.matcher(text).results()
                .map(MatchResult::group)
                .collect(Collectors.groupingBy(group -> group, Collectors.counting()))
                .entrySet()
                .stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("\n");
    }

    /** The spaces and tabs right before an offset. */
    private static String indent(String text, int offset) {
        String before = text.substring(0, Math.max(offset, 0));
        int start = before.length();
        while (start > 0 && " \t".indexOf(before.charAt(start - 1)) >= 0) {
            start--;
        }
        return before.substring(start);
    }

    /** Every element with its path and value; the same outline means the same content. */
    private static List<String> outline(Element project) {
        return project.withDescendants().map(element -> element.path() + "=" + element.value()).toList();
    }

    // ---- the XML reader ----

    /**
     * Reads the elements with their positions. Positions come from line and column, because the reader's character
     * offset is wrong in large files. Line and column are wrong in rare cases too, so every edit compares the text
     * at a position with what it expects there.
     */
    private static Element parse(String text) {
        int[] lineStarts = IntStream.concat(
                        IntStream.of(0), LINE_END.matcher(text).results().mapToInt(MatchResult::end))
                .toArray();
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        Element document = new Element("", null, 0, 0);
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(text));
            Element current = document;
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        int content = offset(lineStarts, reader.getLocation());
                        int start = text.lastIndexOf('<', content - 1);
                        Element child = new Element(reader.getLocalName(), current, start, content);
                        current.children.add(child);
                        current = child;
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> current.text += reader.getText();
                    case XMLStreamConstants.END_ELEMENT -> {
                        current.close = text.lastIndexOf('<', offset(lineStarts, reader.getLocation()) - 1);
                        current = current.parent;
                    }
                    default -> {
                        // Comments and processing instructions are not needed.
                    }
                }
            }
        } catch (XMLStreamException e) {
            throw new EditException("pom.xml is not valid XML: " + e.getMessage().replaceAll("\\s+", " "));
        }
        Element project = document.children.getFirst();
        if (!project.name.equals("project")) {
            throw new EditException("The root element of pom.xml is not <project>.");
        }
        return project;
    }

    private static int offset(int[] lineStarts, Location location) {
        return lineStarts[Math.min(location.getLineNumber(), lineStarts.length) - 1] + location.getColumnNumber() - 1;
    }

    /** One element: its tag starts at start, its content at content, and its closing tag at close. */
    private static final class Element {

        private final String name;
        private final Element parent;
        private final int start;
        private final int content;
        private final List<Element> children = new ArrayList<>();
        private int close;
        private String text = "";

        private Element(String name, Element parent, int start, int content) {
            this.name = name;
            this.parent = parent;
            this.start = start;
            this.content = content;
        }

        private Stream<Element> all(String... path) {
            Stream<Element> found = Stream.of(this);
            for (String name : path) {
                found = found.flatMap(element -> element.children.stream()).filter(child -> child.name.equals(name));
            }
            return found;
        }

        private Optional<Element> child(String name) {
            return all(name).findFirst();
        }

        private String value() {
            return children.isEmpty() ? text.strip() : "";
        }

        private String value(String childName) {
            return child(childName).map(Element::value).orElse("");
        }

        private boolean isManaged() {
            return parent.parent.name.equals("dependencyManagement");
        }

        private String path() {
            return parent == null ? name : parent.path() + "/" + name;
        }

        private Stream<Element> withDescendants() {
            return Stream.concat(Stream.of(this), children.stream().flatMap(Element::withDescendants));
        }
    }
}
