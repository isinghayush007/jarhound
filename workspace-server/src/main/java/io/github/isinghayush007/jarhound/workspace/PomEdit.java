package io.github.isinghayush007.jarhound.workspace;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NamedNodeMap;

/**
 * Edits one version in a pom.xml as text: every byte outside the edited value, and every byte of
 * comments, whitespace, line endings and the XML declaration, stays as it was.
 */
final class PomEdit {

    private PomEdit() {
    }

    record Result(String text, String changedIn, List<String> alsoChanges) {
    }

    /** The pom.xml cannot be changed safely; the message tells the caller why in plain words. */
    static final class EditException extends Exception {

        EditException(String message) {
            super(message);
        }
    }

    /** Sets the version of a groupId:artifactId package in the pom text, or throws EditException without a partial edit. */
    static Result apply(String text, String pkg, String fromVersion, String newVersion) throws EditException {
        String[] coords = splitPackage(pkg);
        String groupId = coords[0];
        String artifactId = coords[1];

        Element project = readProject(text);

        List<Element> declarations = declarations(project, groupId, artifactId);
        if (declarations.isEmpty()) {
            checkProfiles(project, pkg, Set.of());
            return addToDependencyManagement(text, project, groupId, artifactId, newVersion);
        }

        List<Versioned> versioned = new ArrayList<>();
        List<Element> unversioned = new ArrayList<>();
        for (Element declaration : declarations) {
            Element version = child(declaration, "version");
            if (version == null) {
                unversioned.add(declaration);
            } else {
                versioned.add(new Versioned(declaration, version, parseVersionRef(version)));
            }
        }

        if (versioned.isEmpty()) {
            checkProfiles(project, pkg, Set.of());
            List<Element> managed = new ArrayList<>();
            for (Element declaration : unversioned) {
                if (isInDependencyManagement(declaration)) {
                    managed.add(declaration);
                }
            }
            if (managed.size() > 1) {
                throw new EditException("Package " + pkg + " is declared more than once in <dependencyManagement>.");
            }
            if (managed.size() == 1) {
                Element declaration = managed.get(0);
                String newText = insertVersionElement(text, declaration, newVersion);
                verifyInsert(text, newText, declaration.path, spec("version", newVersion));
                return new Result(newText, "dependencyManagement", List.of());
            }
            return addToDependencyManagement(text, project, groupId, artifactId, newVersion);
        }

        Set<String> propertyNames = new LinkedHashSet<>();
        for (Versioned item : versioned) {
            if (item.ref() instanceof PropertyRef propertyRef) {
                propertyNames.add(propertyRef.name());
            }
        }
        checkProfiles(project, pkg, propertyNames);
        Map<String, PropertyInfo> properties = new LinkedHashMap<>();
        Set<String> effective = new LinkedHashSet<>();
        for (Versioned item : versioned) {
            if (item.ref() instanceof ExplicitRef explicit) {
                effective.add(explicit.value());
            } else {
                String name = ((PropertyRef) item.ref()).name();
                PropertyInfo property = properties.get(name);
                if (property == null) {
                    property = findProperty(project, name, pkg);
                    properties.put(name, property);
                }
                effective.add(property.value());
            }
        }
        if (effective.size() > 1) {
            throw new EditException("Package " + pkg + " is declared with different versions: "
                    + String.join(", ", effective) + ".");
        }
        String current = effective.iterator().next();
        if (!current.equals(fromVersion)) {
            throw new EditException("The version of " + pkg + " in pom.xml (" + current
                    + ") does not match the resolved version " + fromVersion + ".");
        }

        boolean anyProperty = versioned.stream().anyMatch(v -> v.ref() instanceof PropertyRef);
        boolean anyExplicit = versioned.stream().anyMatch(v -> v.ref() instanceof ExplicitRef);
        if (anyProperty && anyExplicit) {
            throw new EditException("Package " + pkg
                    + " is declared once with a property and once with a literal version; cannot change it safely.");
        }

        if (anyProperty) {
            if (propertyNames.size() != 1) {
                throw new EditException("Package " + pkg + " uses more than one property for its version.");
            }
            String propertyName = propertyNames.iterator().next();
            PropertyInfo property = properties.get(propertyName);
            String newText = replaceValue(text, property.element(), newVersion);
            verifyReplace(text, newText, Map.of(property.element().path, fromVersion), newVersion);
            return new Result(newText, "property", alsoChanges(project, pkg, propertyName));
        }

        Map<String, String> targets = new TreeMap<>();
        List<int[]> ranges = new ArrayList<>();
        for (Versioned item : versioned) {
            ExplicitRef explicit = (ExplicitRef) item.ref();
            int[] range = tokenRange(item.versionElement());
            ranges.add(range);
            targets.put(item.versionElement().path, explicit.value());
        }
        String newText = replaceRanges(text, ranges, newVersion);
        verifyReplace(text, newText, targets, newVersion);
        boolean inDependencies = false;
        for (Versioned item : versioned) {
            if (!isInDependencyManagement(item.declaration())) {
                inDependencies = true;
                break;
            }
        }
        return new Result(newText, inDependencies ? "dependency" : "dependencyManagement", List.of());
    }

    /** Returns the module paths listed in the root pom, or an empty list when there are none. */
    static List<String> modules(String text) {
        try {
            Element project = readProject(text);
            Element modules = child(project, "modules");
            if (modules == null) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (Element module : children(modules, "module")) {
                if (module.children.isEmpty()) {
                    String value = text(module);
                    if (!value.isEmpty()) {
                        names.add(value);
                    }
                }
            }
            return names;
        } catch (EditException e) {
            return List.of();
        }
    }

    /** True when this (module) pom declares the package and sets its version, literally or with a property. */
    static boolean moduleSetsVersion(String text, String pkg) {
        try {
            String[] coords = splitPackage(pkg);
            Element project = readProject(text);
            for (Element dependency : allDependencyDeclarations(project)) {
                if (isPackage(dependency, coords[0], coords[1]) && child(dependency, "version") != null) {
                    return true;
                }
            }
            return false;
        } catch (EditException e) {
            return false;
        }
    }

    /** Returns dependency entries from dependencies, dependencyManagement and profiles, not plugins. */
    private static List<Element> allDependencyDeclarations(Element project) {
        List<Element> found = new ArrayList<>();
        addDependencyEntries(project, found);
        Element profiles = child(project, "profiles");
        if (profiles != null) {
            for (Element profile : children(profiles, "profile")) {
                addDependencyEntries(profile, found);
            }
        }
        return found;
    }

    private static void addDependencyEntries(Element container, List<Element> found) {
        Element dependencies = child(container, "dependencies");
        if (dependencies != null) {
            found.addAll(children(dependencies, "dependency"));
        }
        Element management = child(container, "dependencyManagement");
        if (management != null) {
            Element managed = child(management, "dependencies");
            if (managed != null) {
                found.addAll(children(managed, "dependency"));
            }
        }
    }

    private record Versioned(Element declaration, Element versionElement, VersionRef ref) {
    }

    private sealed interface VersionRef permits ExplicitRef, PropertyRef {
    }

    private record ExplicitRef(String value) implements VersionRef {
    }

    private record PropertyRef(String name) implements VersionRef {
    }

    private record PropertyInfo(Element element, String value) {
    }

    // ---- finding what the text says ----

    /** Returns the project element, rejecting a pom that is not rooted at <project>. */
    private static Element readProject(String text) throws EditException {
        Element root = scan(text);
        if (!"project".equals(root.name)) {
            throw new EditException("pom.xml root element is not <project>.");
        }
        return root;
    }

    private static List<Element> declarations(Element project, String groupId, String artifactId) throws EditException {
        List<Element> found = new ArrayList<>();
        Element dependencies = child(project, "dependencies");
        if (dependencies != null) {
            for (Element dependency : children(dependencies, "dependency")) {
                if (isPackage(dependency, groupId, artifactId)) {
                    found.add(dependency);
                }
            }
        }
        Element management = child(project, "dependencyManagement");
        if (management != null) {
            Element managedDependencies = child(management, "dependencies");
            if (managedDependencies != null) {
                for (Element dependency : children(managedDependencies, "dependency")) {
                    if (isPackage(dependency, groupId, artifactId)) {
                        found.add(dependency);
                    }
                }
            }
        }
        return found;
    }

    private static boolean isInDependencyManagement(Element dependency) throws EditException {
        Element parent = dependency.parent;
        if (parent == null || !"dependencies".equals(parent.name) || parent.parent == null) {
            return false;
        }
        return "dependencyManagement".equals(parent.parent.name)
                && parent.parent.parent != null
                && parent.parent.parent.parent == null;
    }

    /** Checks that no profile declares the package, and no named property is set in a profile. */
    private static void checkProfiles(Element project, String pkg, Set<String> propertyNames) throws EditException {
        String[] coords = splitPackage(pkg);
        Element profiles = child(project, "profiles");
        if (profiles == null) {
            return;
        }
        for (Element profile : children(profiles, "profile")) {
            List<Element> profileDependencies = new ArrayList<>();
            addDependencyEntries(profile, profileDependencies);
            for (Element dependency : profileDependencies) {
                if (isPackage(dependency, coords[0], coords[1])) {
                    throw new EditException("Package " + pkg + " is declared in a profile; cannot change it safely.");
                }
            }
            if (propertyNames != null) {
                Element properties = child(profile, "properties");
                if (properties != null) {
                    for (Element property : properties.children) {
                        if (propertyNames.contains(property.name)) {
                            throw new EditException("Property ${" + property.name
                                    + "} is also set in a profile; cannot change it safely.");
                        }
                    }
                }
            }
        }
    }

    private static boolean isPackage(Element dependency, String groupId, String artifactId) throws EditException {
        if (!"dependency".equals(dependency.name)) {
            return false;
        }
        Element g = child(dependency, "groupId");
        Element a = child(dependency, "artifactId");
        if (g == null || a == null) {
            return false;
        }
        return groupId.equals(text(g)) && artifactId.equals(text(a));
    }

    /** Reads a <version> element as an explicit, property or refused version. */
    private static VersionRef parseVersionRef(Element version) throws EditException {
        String value = text(version);
        if (value.isEmpty()) {
            throw new EditException("A <version> element is empty.");
        }
        if (value.startsWith("${")) {
            if (!value.matches("\\$\\{[^{}]+\\}")) {
                throw new EditException("Unsupported version expression " + value + " in pom.xml.");
            }
            String name = value.substring(2, value.length() - 1).strip();
            if (name.isEmpty()) {
                throw new EditException("Unsupported version expression " + value + " in pom.xml.");
            }
            return new PropertyRef(name);
        }
        if (value.contains("${")) {
            throw new EditException("Unsupported version expression " + value + " in pom.xml.");
        }
        if (isRange(value)) {
            throw new EditException("Version " + value + " in pom.xml is a version range; cannot change it safely.");
        }
        if (!isPlainVersion(value)) {
            throw new EditException("Unsupported version " + value + " in pom.xml.");
        }
        return new ExplicitRef(value);
    }

    /** Resolves a property name to its <properties> element and value. */
    private static PropertyInfo findProperty(Element project, String name, String pkg) throws EditException {
        Element properties = child(project, "properties");
        if (properties == null) {
            throw new EditException("Property ${" + name + "} is not defined in this pom.xml (it may be in another "
                    + "file); cannot change it safely.");
        }
        List<Element> matches = children(properties, name);
        if (matches.isEmpty()) {
            throw new EditException("Property ${" + name + "} is not defined in this pom.xml (it may be in another "
                    + "file); cannot change it safely.");
        }
        if (matches.size() > 1) {
            throw new EditException("Property ${" + name + "} is defined more than once in pom.xml.");
        }
        Element property = matches.get(0);
        String value = text(property);
        if (value.isEmpty()) {
            throw new EditException("Property ${" + name + "} is empty in pom.xml.");
        }
        if (isRange(value)) {
            throw new EditException("Property ${" + name + "} in pom.xml is a version range; cannot change it safely.");
        }
        if (value.contains("${") || !isPlainVersion(value)) {
            throw new EditException("Property ${" + name + "} in pom.xml is not a plain version.");
        }
        return new PropertyInfo(property, value);
    }

    /** Returns every other package whose <version> is exactly the property, in document order. */
    private static List<String> alsoChanges(Element project, String pkg, String propertyName) throws EditException {
        String reference = "${" + propertyName + "}";
        LinkedHashSet<String> packages = new LinkedHashSet<>();
        for (Element el : walk(project)) {
            if (!"dependency".equals(el.name)) {
                continue;
            }
            Element version = child(el, "version");
            if (version == null || !version.children.isEmpty() || !reference.equals(text(version))) {
                continue;
            }
            Element g = child(el, "groupId");
            Element a = child(el, "artifactId");
            if (g == null || a == null || !g.children.isEmpty() || !a.children.isEmpty()) {
                continue;
            }
            String other = text(g) + ":" + text(a);
            if (!other.equals(pkg) && !other.equals(":")) {
                packages.add(other);
            }
        }
        return List.copyOf(packages);
    }

    // ---- making the edit ----

    private static Result addToDependencyManagement(
            String text, Element project, String groupId, String artifactId, String newVersion) throws EditException {
        Element management = child(project, "dependencyManagement");
        Spec dependency = dependencySpec(groupId, artifactId, newVersion);
        if (management == null) {
            String newText = createDependencyManagement(text, project, groupId, artifactId, newVersion);
            verifyInsert(text, newText, project.path, spec("dependencyManagement", List.of(spec("dependencies",
                    List.of(dependency)))));
            return new Result(newText, "dependencyManagement", List.of());
        }
        Element dependencies = child(management, "dependencies");
        if (dependencies == null) {
            String newText = createDependenciesInManagement(text, management, groupId, artifactId, newVersion);
            verifyInsert(text, newText, management.path,
                    spec("dependencies", List.of(dependency)));
            return new Result(newText, "dependencyManagement", List.of());
        }
        String newText = insertDependency(text, dependencies, groupId, artifactId, newVersion);
        verifyInsert(text, newText, dependencies.path, dependency);
        return new Result(newText, "dependencyManagement", List.of());
    }

    /** Inserts a new <dependencyManagement> section into the project before <dependencies> or <build>, or at the end. */
    private static String createDependencyManagement(
            String text, Element project, String groupId, String artifactId, String newVersion) throws EditException {
        String eol = eol(text);
        String unit = indentUnit(text);
        String base = projectIndent(text, project);
        String childIndent = firstChildIndent(text, project, base + unit);
        String l2 = childIndent + unit;
        String l3 = childIndent + unit + unit;
        String l4 = childIndent + unit + unit + unit;
        List<String> lines = List.of(
                childIndent + "<dependencyManagement>",
                l2 + "<dependencies>",
                l3 + "<dependency>",
                l4 + "<groupId>" + groupId + "</groupId>",
                l4 + "<artifactId>" + artifactId + "</artifactId>",
                l4 + "<version>" + newVersion + "</version>",
                l3 + "</dependency>",
                l2 + "</dependencies>",
                childIndent + "</dependencyManagement>");
        String block = String.join(eol, lines);
        Element anchor = child(project, "dependencies");
        if (anchor == null) {
            anchor = child(project, "build");
        }
        return insertSectionBefore(text, project, anchor, block, eol, base);
    }

    /** Inserts a <dependencies> section with one dependency into an existing <dependencyManagement>. */
    private static String createDependenciesInManagement(
            String text, Element management, String groupId, String artifactId, String newVersion)
            throws EditException {
        String eol = eol(text);
        String unit = indentUnit(text);
        String mgmtIndent = lineIndent(text, management.start);
        String depsIndent = firstChildIndent(text, management, mgmtIndent + unit);
        String depIndent = depsIndent + unit;
        String fieldIndent = depIndent + unit;
        List<String> lines = List.of(
                depsIndent + "<dependencies>",
                depIndent + "<dependency>",
                fieldIndent + "<groupId>" + groupId + "</groupId>",
                fieldIndent + "<artifactId>" + artifactId + "</artifactId>",
                fieldIndent + "<version>" + newVersion + "</version>",
                depIndent + "</dependency>",
                depsIndent + "</dependencies>");
        String block = String.join(eol, lines);
        if (management.selfClosing) {
            return expandSelfClosing(text, management, block, eol, mgmtIndent);
        }
        return insertBeforeCloseTag(text, management, block, eol, mgmtIndent);
    }

    /** Inserts a new <dependency> into an existing <dependencies> element, following its indentation and line endings. */
    private static String insertDependency(
            String text, Element dependencies, String groupId, String artifactId, String newVersion)
            throws EditException {
        String eol = eol(text);
        String unit = indentUnit(text);
        if (dependencies.selfClosing) {
            String parentIndent = lineIndent(text, dependencies.start);
            String depIndent = parentIndent + unit;
            String fieldIndent = depIndent + unit;
            List<String> lines = List.of(
                    depIndent + "<dependency>",
                    fieldIndent + "<groupId>" + groupId + "</groupId>",
                    fieldIndent + "<artifactId>" + artifactId + "</artifactId>",
                    fieldIndent + "<version>" + newVersion + "</version>",
                    depIndent + "</dependency>");
            return expandSelfClosing(text, dependencies, String.join(eol, lines), eol, parentIndent);
        }
        String inside = text.substring(dependencies.openEnd, dependencies.closeStart);
        boolean multiline = inside.indexOf('\n') >= 0 || inside.indexOf('\r') >= 0;
        if (!multiline) {
            String inline = "<dependency><groupId>" + groupId + "</groupId><artifactId>" + artifactId
                    + "</artifactId><version>" + newVersion + "</version></dependency>";
            return text.substring(0, dependencies.closeStart) + inline + text.substring(dependencies.closeStart);
        }
        String depsIndent = lineIndent(text, dependencies.start);
        List<Element> existing = dependencies.children;
        String depIndent = depsIndent + unit;
        String fieldIndent = depIndent + unit;
        if (!existing.isEmpty() && onlyIndentBefore(text, existing.get(0).start)) {
            depIndent = lineIndent(text, existing.get(0).start);
            Element first = existing.get(0);
            if (text.substring(first.start, first.end).indexOf('\n') < 0
                    && text.substring(first.start, first.end).indexOf('\r') < 0) {
                String inline = depIndent + "<dependency><groupId>" + groupId + "</groupId><artifactId>"
                        + artifactId + "</artifactId><version>" + newVersion + "</version></dependency>";
                return insertBeforeCloseTag(text, dependencies, inline, eol, depsIndent);
            }
            if (!first.children.isEmpty() && onlyIndentBefore(text, first.children.get(0).start)) {
                fieldIndent = lineIndent(text, first.children.get(0).start);
            } else {
                fieldIndent = depIndent + unit;
            }
        }
        List<String> lines = List.of(
                depIndent + "<dependency>",
                fieldIndent + "<groupId>" + groupId + "</groupId>",
                fieldIndent + "<artifactId>" + artifactId + "</artifactId>",
                fieldIndent + "<version>" + newVersion + "</version>",
                depIndent + "</dependency>");
        String block = String.join(eol, lines);
        return insertBeforeCloseTag(text, dependencies, block, eol, depsIndent);
    }

    /** Adds a <version> element to an existing dependency entry, after <artifactId> when there is one. */
    private static String insertVersionElement(String text, Element dependency, String newVersion) throws EditException {
        String eol = eol(text);
        String unit = indentUnit(text);
        Element anchor = child(dependency, "artifactId");
        if (anchor == null) {
            anchor = child(dependency, "groupId");
        }
        String depIndent = lineIndent(text, dependency.start);
        if (anchor == null) {
            if (dependency.selfClosing) {
                throw new EditException("A dependency has no groupId or artifactId.");
            }
            String childIndent = firstChildIndent(text, dependency, depIndent + unit);
            String block = childIndent + "<version>" + newVersion + "</version>";
            return insertBeforeCloseTag(text, dependency, block, eol, depIndent);
        }
        String indent = lineIndent(text, anchor.start);
        int nextStart = anchor.end;
        while (nextStart < text.length() && isXmlSpace(text.charAt(nextStart))) {
            nextStart++;
        }
        boolean breaksBeforeNext = nextStart > anchor.end
                && (text.substring(anchor.end, nextStart).indexOf('\n') >= 0
                        || text.substring(anchor.end, nextStart).indexOf('\r') >= 0);
        if (breaksBeforeNext) {
            int lineStart = lineStart(text, nextStart);
            String line = indent + "<version>" + newVersion + "</version>" + eol;
            return text.substring(0, lineStart) + line + text.substring(lineStart);
        }
        String inline = "<version>" + newVersion + "</version>";
        return text.substring(0, anchor.end) + inline + text.substring(anchor.end);
    }

    private static String expandSelfClosing(String text, Element element, String childBlock, String eol, String indent) {
        String rawTag = text.substring(element.start, element.openEnd);
        String open = rawTag.substring(0, rawTag.length() - 2) + ">";
        String close = "</" + element.rawName + ">";
        String block = open + eol + childBlock + eol + indent + close;
        return text.substring(0, element.start) + block + text.substring(element.openEnd);
    }

    private static String insertSectionBefore(
            String text, Element project, Element anchor, String block, String eol, String projectIndent) {
        if (anchor != null) {
            if (onlyIndentBefore(text, anchor.start)) {
                int lineStart = lineStart(text, anchor.start);
                return text.substring(0, lineStart) + block + eol + text.substring(lineStart);
            }
            return text.substring(0, anchor.start) + eol + block + eol + text.substring(anchor.start);
        }
        return insertBeforeCloseTag(text, project, block, eol, projectIndent);
    }

    /** Inserts a block on its own line just before an element's close tag, keeping the close tag's indent. */
    private static String insertBeforeCloseTag(
            String text, Element element, String block, String eol, String fallbackIndent) {
        int closeStart = element.closeStart;
        int lineStart = lineStart(text, closeStart);
        String before = text.substring(lineStart, closeStart);
        if (onlyWhitespace(before)) {
            return text.substring(0, lineStart) + block + eol + text.substring(lineStart);
        }
        return text.substring(0, closeStart) + eol + block + eol + fallbackIndent + text.substring(closeStart);
    }

    /** Replaces one value token in the text. */
    private static String replaceValue(String text, Element element, String newValue) throws EditException {
        int[] range = tokenRange(element);
        return text.substring(0, range[0]) + newValue + text.substring(range[1]);
    }

    /** Replaces several non-overlapping ranges in the original text with the same value. */
    private static String replaceRanges(String text, List<int[]> ranges, String newValue) {
        ranges.sort(Comparator.comparingInt((int[] range) -> range[0]).reversed());
        StringBuilder result = new StringBuilder(text);
        for (int[] range : ranges) {
            result.replace(range[0], range[1], newValue);
        }
        return result.toString();
    }

    // ---- checking the new text before it is written ----

    private record Spec(String name, String text, List<Spec> children) {
    }

    private static Spec spec(String name, String text) {
        return new Spec(name, text, List.of());
    }

    private static Spec spec(String name, List<Spec> children) {
        return new Spec(name, null, children);
    }

    private static Spec dependencySpec(String groupId, String artifactId, String version) {
        return spec("dependency", List.of(
                spec("groupId", groupId),
                spec("artifactId", artifactId),
                spec("version", version)));
    }

    /** Parses old and new text and checks that only the named element values changed, nothing else. */
    private static void verifyReplace(
            String oldText, String newText, Map<String, String> targetPaths, String newValue) throws EditException {
        DomView oldView;
        DomView newView;
        try {
            oldView = domesticate(PomReader.parseText(oldText));
            newView = domesticate(PomReader.parseText(newText));
        } catch (PomReader.PomException e) {
            throw new EditException("The edited pom.xml would not be valid XML: " + e.getMessage());
        }
        if (!oldView.comments().equals(newView.comments())) {
            throw new EditException("The edit would change XML comments; nothing was written.");
        }
        compareReplace(oldView.root(), newView.root(), targetPaths, newValue);
    }

    private static void compareReplace(
            DomNode oldNode, DomNode newNode, Map<String, String> targets, String newValue) throws EditException {
        if (!oldNode.name.equals(newNode.name)
                || !oldNode.attrs.equals(newNode.attrs)
                || oldNode.children.size() != newNode.children.size()) {
            throw new EditException("The edit would change more than the version; nothing was written.");
        }
        String expectedOld = targets.get(oldNode.path);
        if (expectedOld != null) {
            String oldRaw = oldNode.rawText;
            String newRaw = newNode.rawText;
            if (!oldRaw.strip().equals(expectedOld) || !newRaw.strip().equals(newValue)) {
                throw new EditException("The edit did not set only the intended value; nothing was written.");
            }
            int first = 0;
            while (first < oldRaw.length() && isXmlSpace(oldRaw.charAt(first))) {
                first++;
            }
            int last = oldRaw.length() - 1;
            while (last >= 0 && isXmlSpace(oldRaw.charAt(last))) {
                last--;
            }
            String expectedRaw = oldRaw.substring(0, first) + newValue + oldRaw.substring(last + 1);
            if (!expectedRaw.equals(newRaw)) {
                throw new EditException("The edit would change formatting around the value; nothing was written.");
            }
        } else if (!oldNode.rawText.equals(newNode.rawText)) {
            throw new EditException("The edit would change another text value; nothing was written.");
        }
        for (int i = 0; i < oldNode.children.size(); i++) {
            compareReplace(oldNode.children.get(i), newNode.children.get(i), targets, newValue);
        }
    }

    /** Checks that new text is old text with exactly one extra child subtree under parentPath. */
    private static void verifyInsert(
            String oldText, String newText, String parentPath, Spec extra) throws EditException {
        DomView oldView;
        DomView newView;
        try {
            oldView = domesticate(PomReader.parseText(oldText));
            newView = domesticate(PomReader.parseText(newText));
        } catch (PomReader.PomException e) {
            throw new EditException("The edited pom.xml would not be valid XML: " + e.getMessage());
        }
        if (!oldView.comments().equals(newView.comments())) {
            throw new EditException("The edit would change XML comments; nothing was written.");
        }
        compareInsert(oldView.root(), newView.root(), parentPath, extra);
    }

    private static void compareInsert(
            DomNode oldNode, DomNode newNode, String parentPath, Spec extra) throws EditException {
        if (!oldNode.name.equals(newNode.name) || !oldNode.attrs.equals(newNode.attrs)) {
            throw new EditException("The edit would change more than the new dependency; nothing was written.");
        }
        if (!oldNode.rawText.strip().equals(newNode.rawText.strip())) {
            throw new EditException("The edit would change another text value; nothing was written.");
        }
        if (oldNode.path.equals(parentPath)) {
            if (newNode.children.size() != oldNode.children.size() + 1) {
                throw new EditException("The edit would add the wrong number of elements; nothing was written.");
            }
            int insertedAt = -1;
            for (int candidate = 0; candidate <= oldNode.children.size(); candidate++) {
                if (matchesExtra(newNode.children.get(candidate), extra)
                        && childrenMatchExcept(oldNode.children, newNode.children, candidate, parentPath, extra)) {
                    insertedAt = candidate;
                    break;
                }
            }
            if (insertedAt < 0) {
                throw new EditException("The edit did not add exactly the intended dependency; nothing was written.");
            }
            return;
        }
        if (oldNode.children.size() != newNode.children.size()) {
            throw new EditException("The edit would add an element in the wrong place; nothing was written.");
        }
        for (int i = 0; i < oldNode.children.size(); i++) {
            compareInsert(oldNode.children.get(i), newNode.children.get(i), parentPath, extra);
        }
    }

    private static boolean childrenMatchExcept(
            List<DomNode> oldChildren, List<DomNode> newChildren, int skip, String parentPath, Spec extra) {
        int j = 0;
        for (int i = 0; i < newChildren.size(); i++) {
            if (i == skip) {
                continue;
            }
            DomNode oldChild = oldChildren.get(j++);
            try {
                compareInsert(oldChild, newChildren.get(i), parentPath, extra);
            } catch (EditException e) {
                return false;
            }
        }
        return true;
    }

    /** Checks a new subtree against the expected element names, structure and values. */
    private static boolean matchesExtra(DomNode node, Spec spec) {
        if (!node.name.equals(spec.name) || !node.attrs.isEmpty()) {
            return false;
        }
        if (spec.text != null) {
            return node.children.isEmpty() && node.rawText.strip().equals(spec.text);
        }
        if (!node.rawText.strip().isEmpty() || node.children.size() != spec.children.size()) {
            return false;
        }
        for (int i = 0; i < spec.children.size(); i++) {
            if (!matchesExtra(node.children.get(i), spec.children.get(i))) {
                return false;
            }
        }
        return true;
    }

    private record DomNode(
            String name, String path, Map<String, String> attrs, String rawText, List<DomNode> children) {
    }

    private record DomView(DomNode root, List<String> comments) {
    }

    private static DomView domesticate(Document document) {
        List<String> comments = new ArrayList<>();
        DomNode root = domesticateElement(document.getDocumentElement(), "0", comments);
        return new DomView(root, comments);
    }

    private static DomNode domesticateElement(
            org.w3c.dom.Element element, String path, List<String> comments) {
        Map<String, String> attrs = new TreeMap<>();
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attr = attributes.item(i);
            if (attr instanceof Attr a) {
                attrs.put(a.getName(), a.getValue());
            }
        }
        StringBuilder direct = new StringBuilder();
        List<DomNode> children = new ArrayList<>();
        int childIndex = 0;
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                children.add(domesticateElement((org.w3c.dom.Element) node, path + "." + childIndex++, comments));
            } else if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
                direct.append(node.getNodeValue());
            } else if (node.getNodeType() == Node.COMMENT_NODE) {
                comments.add(node.getNodeValue());
            }
        }
        return new DomNode(localName(element.getNodeName()), path, attrs, direct.toString(), children);
    }

    // ---- small text helpers ----

    private static boolean isRange(String value) {
        return value.indexOf('[') >= 0 || value.indexOf(']') >= 0
                || value.indexOf('(') >= 0 || value.indexOf(')') >= 0 || value.indexOf(',') >= 0;
    }

    private static boolean isPlainVersion(String value) {
        if (value == null || value.isEmpty() || value.length() > 200) {
            return false;
        }
        return value.matches("[A-Za-z0-9][A-Za-z0-9._+-]*");
    }

    private static String[] splitPackage(String pkg) throws EditException {
        if (pkg == null) {
            throw new EditException("Package must be groupId:artifactId.");
        }
        int colon = pkg.indexOf(':');
        if (colon <= 0 || colon != pkg.lastIndexOf(':') || colon == pkg.length() - 1) {
            throw new EditException("Package must be groupId:artifactId.");
        }
        return new String[] {pkg.substring(0, colon), pkg.substring(colon + 1)};
    }

    private static String eol(String text) {
        int crlf = 0;
        int lf = 0;
        int cr = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    crlf++;
                    i++;
                } else {
                    cr++;
                }
            } else if (c == '\n') {
                lf++;
            }
        }
        if (crlf >= lf && crlf >= cr && crlf > 0) {
            return "\r\n";
        }
        return lf > 0 ? "\n" : (cr > 0 ? "\r" : "\n");
    }

    private static String indentUnit(String text) {
        List<String> indents = new ArrayList<>();
        int start = 0;
        while (start <= text.length()) {
            int end = start;
            while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') {
                end++;
            }
            String line = text.substring(start, end);
            int i = 0;
            while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                i++;
            }
            if (i < line.length()) {
                String indent = line.substring(0, i);
                if (!indent.isEmpty()) {
                    indents.add(indent);
                }
            }
            if (end >= text.length()) {
                break;
            }
            if (text.charAt(end) == '\r' && end + 1 < text.length() && text.charAt(end + 1) == '\n') {
                start = end + 2;
            } else {
                start = end + 1;
            }
        }
        return indents.stream()
                .min(Comparator.comparingInt(String::length))
                .orElse("  ");
    }

    private static String projectIndent(String text, Element project) {
        int lineStart = lineStart(text, project.start);
        String before = text.substring(lineStart, project.start);
        return onlyWhitespace(before) ? before : "";
    }

    private static String firstChildIndent(String text, Element parent, String fallback) {
        for (Element child : parent.children) {
            if (onlyIndentBefore(text, child.start)) {
                return lineIndent(text, child.start);
            }
        }
        return fallback;
    }

    private static int lineStart(String text, int offset) {
        int i = offset;
        while (i > 0 && text.charAt(i - 1) != '\n' && text.charAt(i - 1) != '\r') {
            i--;
        }
        return i;
    }

    /** Returns the whitespace at the start of the line containing offset. */
    private static String lineIndent(String text, int offset) {
        int start = lineStart(text, offset);
        int i = start;
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        return text.substring(start, i);
    }

    private static boolean onlyIndentBefore(String text, int offset) {
        return onlyWhitespace(text.substring(lineStart(text, offset), offset));
    }

    private static boolean onlyWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != ' ' && c != '\t') {
                return false;
            }
        }
        return true;
    }

    private static boolean isXmlSpace(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private static String localName(String name) {
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    // ---- source text scanner, tracking offsets for every element ----

    private static final class TextSpan {
        final int start;
        final int end;
        final String raw;
        final boolean cdata;

        TextSpan(int start, int end, String raw, boolean cdata) {
            this.start = start;
            this.end = end;
            this.raw = raw;
            this.cdata = cdata;
        }

        String decoded() {
            return cdata ? raw : decodeEntities(raw);
        }
    }

    private static final class Element {
        final String name;
        final String rawName;
        final String path;
        final int start;
        final int openEnd;
        final boolean selfClosing;
        final List<Element> children = new ArrayList<>();
        final List<TextSpan> texts = new ArrayList<>();
        Element parent;
        int closeStart = -1;
        int end = -1;

        Element(String name, String rawName, String path, int start, int openEnd, boolean selfClosing) {
            this.name = name;
            this.rawName = rawName;
            this.path = path;
            this.start = start;
            this.openEnd = openEnd;
            this.selfClosing = selfClosing;
        }
    }

    private static Element scan(String text) throws EditException {
        int length = text.length();
        int p = 0;
        Deque<Element> stack = new ArrayDeque<>();
        Element root = null;
        while (p < length) {
            int lt = text.indexOf('<', p);
            if (lt < 0) {
                if (!stack.isEmpty()) {
                    stack.peek().texts.add(new TextSpan(p, length, text.substring(p), false));
                }
                break;
            }
            if (lt > p && !stack.isEmpty()) {
                stack.peek().texts.add(new TextSpan(p, lt, text.substring(p, lt), false));
            }
            if (text.startsWith("<!--", lt)) {
                int end = text.indexOf("-->", lt + 4);
                if (end < 0) {
                    throw new EditException("Unclosed XML comment in pom.xml.");
                }
                p = end + 3;
                continue;
            }
            if (text.startsWith("<![CDATA[", lt)) {
                int end = text.indexOf("]]>", lt + 9);
                if (end < 0) {
                    throw new EditException("Unclosed CDATA section in pom.xml.");
                }
                if (!stack.isEmpty()) {
                    stack.peek().texts.add(new TextSpan(lt + 9, end, text.substring(lt + 9, end), true));
                }
                p = end + 3;
                continue;
            }
            if (text.startsWith("<?", lt)) {
                int end = text.indexOf("?>", lt + 2);
                if (end < 0) {
                    throw new EditException("Unclosed processing instruction in pom.xml.");
                }
                p = end + 2;
                continue;
            }
            if (text.startsWith("<!", lt)) {
                throw new EditException("Unsupported XML declaration in pom.xml.");
            }
            if (text.startsWith("</", lt)) {
                int gt = text.indexOf('>', lt + 2);
                if (gt < 0) {
                    throw new EditException("Unclosed XML end tag in pom.xml.");
                }
                String name = text.substring(lt + 2, gt).strip();
                if (stack.isEmpty()) {
                    throw new EditException("Unexpected XML end tag </" + name + ">.");
                }
                Element current = stack.pop();
                if (!current.name.equals(localName(name))) {
                    throw new EditException("Mismatched XML end tag </" + name + ">.");
                }
                current.closeStart = lt;
                current.end = gt + 1;
                p = gt + 1;
                continue;
            }
            int i = lt + 1;
            while (i < length && !isNameEnd(text.charAt(i))) {
                i++;
            }
            String rawName = text.substring(lt + 1, i);
            if (rawName.isEmpty()) {
                throw new EditException("Invalid XML tag in pom.xml.");
            }
            boolean selfClosing = false;
            int tagEnd = -1;
            while (i < length) {
                char c = text.charAt(i);
                if (c == '"' || c == '\'') {
                    int close = text.indexOf(c, i + 1);
                    if (close < 0) {
                        throw new EditException("Unclosed attribute in pom.xml.");
                    }
                    i = close + 1;
                    continue;
                }
                if (c == '/') {
                    if (i + 1 < length && text.charAt(i + 1) == '>') {
                        selfClosing = true;
                        tagEnd = i + 2;
                        break;
                    }
                    i++;
                    continue;
                }
                if (c == '>') {
                    tagEnd = i + 1;
                    break;
                }
                i++;
            }
            if (tagEnd < 0) {
                throw new EditException("Unclosed XML start tag in pom.xml.");
            }
            Element parent = stack.peek();
            String path;
            if (parent == null) {
                if (root != null) {
                    throw new EditException("pom.xml has more than one root element.");
                }
                path = "0";
            } else {
                path = parent.path + "." + parent.children.size();
            }
            Element element = new Element(localName(rawName), rawName, path, lt, tagEnd, selfClosing);
            element.parent = parent;
            if (parent == null) {
                root = element;
            } else {
                parent.children.add(element);
            }
            if (!selfClosing) {
                stack.push(element);
            }
            p = tagEnd;
        }
        if (root == null) {
            throw new EditException("pom.xml is empty.");
        }
        if (!stack.isEmpty()) {
            throw new EditException("Unclosed XML element <" + stack.peek().name + "> in pom.xml.");
        }
        return root;
    }

    private static boolean isNameEnd(char c) {
        return isXmlSpace(c) || c == '>' || c == '/';
    }

    /** Returns the trimmed, decoded text of an element that has no child elements. */
    private static String text(Element element) throws EditException {
        if (!element.children.isEmpty()) {
            throw new EditException("Element <" + element.name + "> contains child elements; unsupported.");
        }
        StringBuilder value = new StringBuilder();
        for (TextSpan span : element.texts) {
            value.append(span.decoded());
        }
        return value.toString().strip();
    }

    /** Returns the [start, end) offsets in the original text of an element's trimmed value. */
    private static int[] tokenRange(Element element) throws EditException {
        if (!element.children.isEmpty()) {
            throw new EditException("Element <" + element.name + "> contains child elements; unsupported.");
        }
        TextSpan valueSpan = null;
        int nonWhitespaceSpans = 0;
        for (TextSpan span : element.texts) {
            boolean hasValue = false;
            for (int i = 0; i < span.raw.length(); i++) {
                if (!isXmlSpace(span.raw.charAt(i))) {
                    hasValue = true;
                    break;
                }
            }
            if (hasValue) {
                nonWhitespaceSpans++;
                valueSpan = span;
            }
        }
        if (nonWhitespaceSpans == 0 || valueSpan == null) {
            throw new EditException("Element <" + element.name + "> has no value.");
        }
        if (nonWhitespaceSpans > 1) {
            throw new EditException("Element <" + element.name + "> has text split by other content; unsupported.");
        }
        int first = 0;
        while (first < valueSpan.raw.length() && isXmlSpace(valueSpan.raw.charAt(first))) {
            first++;
        }
        int last = valueSpan.raw.length() - 1;
        while (last >= 0 && isXmlSpace(valueSpan.raw.charAt(last))) {
            last--;
        }
        return new int[] {valueSpan.start + first, valueSpan.start + last + 1};
    }

    private static String decodeEntities(String raw) {
        if (raw.indexOf('&') < 0) {
            return raw;
        }
        StringBuilder result = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c != '&') {
                result.append(c);
                i++;
                continue;
            }
            int semicolon = raw.indexOf(';', i + 1);
            if (semicolon < 0) {
                result.append(c);
                i++;
                continue;
            }
            String entity = raw.substring(i + 1, semicolon);
            String decoded = switch (entity) {
                case "amp" -> "&";
                case "lt" -> "<";
                case "gt" -> ">";
                case "quot" -> "\"";
                case "apos" -> "'";
                default -> decodeNumeric(entity);
            };
            if (decoded == null) {
                result.append(raw, i, semicolon + 1);
            } else {
                result.append(decoded);
            }
            i = semicolon + 1;
        }
        return result.toString();
    }

    private static String decodeNumeric(String entity) {
        try {
            if (entity.startsWith("#x") || entity.startsWith("#X")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(2), 16)));
            }
            if (entity.startsWith("#")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(1))));
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    private static Element child(Element parent, String name) {
        for (Element child : parent.children) {
            if (name.equals(child.name)) {
                return child;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> matches = new ArrayList<>();
        for (Element child : parent.children) {
            if (name.equals(child.name)) {
                matches.add(child);
            }
        }
        return matches;
    }

    private static List<Element> walk(Element root) {
        List<Element> all = new ArrayList<>();
        Deque<Element> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Element current = stack.pop();
            all.add(current);
            for (int i = current.children.size() - 1; i >= 0; i--) {
                stack.push(current.children.get(i));
            }
        }
        return all;
    }
}
