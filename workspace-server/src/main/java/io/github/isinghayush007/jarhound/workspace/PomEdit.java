package io.github.isinghayush007.jarhound.workspace;

import java.io.StringReader;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.stream.Location;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Edits one version in a pom.xml as text, keeping comments, whitespace, line endings and XML declaration intact. */
final class PomEdit {
    private PomEdit() {}
    record Result(String text, String changedIn, List<String> alsoChanges) {}
    static final class EditException extends Exception { EditException(String message) { super(message); } }
    private record Versioned(Node declaration, Node version, VersionRef ref) {}
    private record VersionRef(String property, String value) {}
    private record PropertyInfo(Node element, String value) {}
    private record Match(boolean matched, boolean unresolved, String raw) {}
    private record Event(String path, String value) {}
    private record Parsed(Node root, List<String> extras, List<Event> events) {}
    private record ProjectContext(String groupId, String artifactId, String version, String parentGroupId,
            String parentArtifactId, String parentVersion, Map<String, String> properties) {}
    private static final String VERIFY_FAIL = "The edit would change more than the intended value; nothing was written.";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^{}]+)\\}"); private static final Pattern PLAIN_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");
    private static EditException err(String message) { return new EditException(message); }
    /** Sets the version of groupId:artifactId in the pom text, or throws without a partial edit. */
    static Result apply(String text, String pkg, String fromVersion, String newVersion) throws EditException {
        String[] coords = splitPackage(pkg); Parsed parsed = parse(text); Node project = parsed.root();
        if (!"project".equals(project.name)) { throw err("pom.xml root element is not <project>."); }
        ProjectContext context = context(project); String unit = indentUnit(text, project);
        List<Node> declarations = declarations(project, context, pkg, coords[0], coords[1]); if (declarations.isEmpty()) {
            checkProfiles(project, context, pkg, Set.of()); return addDependencyManagement(text, parsed, project, coords[0], coords[1], newVersion, unit);
        }
        List<Versioned> versioned = new ArrayList<>(); List<Node> unversioned = new ArrayList<>(); for (Node declaration : declarations) {
            Node version = child(declaration, "version"); if (version == null) unversioned.add(declaration);
            else versioned.add(new Versioned(declaration, version, versionRef(version)));
        }
        if (unversioned.stream().anyMatch(PomEdit::isManaged)) throw err("The managed entry for " + pkg + " in <dependencyManagement> has no <version>; add one by hand.");
        if (versioned.isEmpty()) {
            checkProfiles(project, context, pkg, Set.of());
            return addDependencyManagement(text, parsed, project, coords[0], coords[1], newVersion, unit);
        }
        Set<String> propertyNames = new LinkedHashSet<>(); Map<String, PropertyInfo> properties = new LinkedHashMap<>();
        Set<String> effective = new LinkedHashSet<>(); for (Versioned item : versioned) {
            if (item.ref().property() != null) {
                String name = item.ref().property(); propertyNames.add(name); PropertyInfo property = properties.get(name);
                if (property == null) properties.put(name, property = findProperty(project, name)); effective.add(property.value());
            } else {
                effective.add(item.ref().value());
            }
        }
        checkProfiles(project, context, pkg, propertyNames);
        if (effective.size() > 1) { throw err("Package " + pkg + " is declared with different versions: " + String.join(", ", effective) + "."); }
        String current = effective.iterator().next();
        if (!current.equals(fromVersion)) { throw err("The version of " + pkg + " in pom.xml (" + current + ") does not match the resolved version " + fromVersion + "."); }
        boolean anyProperty = !propertyNames.isEmpty(); boolean anyExplicit = versioned.stream().anyMatch(v -> v.ref().property() == null); if (anyProperty && anyExplicit) {
            throw err("Package " + pkg + " is declared once with a property and once literally; cannot change it safely.");
        }
        if (anyProperty) {
            if (propertyNames.size() != 1) throw err("Package " + pkg + " uses more than one property for its version.");
            String propertyName = propertyNames.iterator().next(); Node propertyNode = properties.get(propertyName).element();
            int[] token = tokenRange(propertyNode, text); String replaced = text.substring(0, token[0]) + newVersion + text.substring(token[1]);
            verifyReplace(parsed, replaced, Map.of(propertyNode.path, fromVersion), newVersion); return new Result(replaced, "property", alsoChanges(project, context, pkg, propertyName));
        }
        Map<String, String> targets = new LinkedHashMap<>(); List<int[]> ranges = new ArrayList<>(); for (Versioned item : versioned) {
            targets.put(item.version().path, item.ref().value()); ranges.add(tokenRange(item.version(), text));
        }
        ranges.sort((a, b) -> Integer.compare(b[0], a[0])); StringBuilder replaced = new StringBuilder(text);
        for (int[] range : ranges) replaced.replace(range[0], range[1], newVersion); String result = replaced.toString();
        verifyReplace(parsed, result, targets, newVersion); boolean inDependencies = versioned.stream().anyMatch(v -> !isManaged(v.declaration()));
        return new Result(result, inDependencies ? "dependency" : "dependencyManagement", List.of());
    }
    /** Inserts a block on its own line before offset, or with line breaks when offset is mid-line. */
    private static String insertBlock(String text, int offset, String block, String eol, String fallbackIndent) {
        int lineStart = lineStart(text, offset); if (onlyWhitespace(text.substring(lineStart, offset))) { return text.substring(0, lineStart) + block + eol + text.substring(lineStart); }
        return text.substring(0, offset) + eol + block + eol + fallbackIndent + text.substring(offset);
    }
    private static VersionRef versionRef(Node version) throws EditException {
        String value = text(version); if (value.isEmpty()) throw err("A <version> element is empty."); if (value.startsWith("${")) {
            String name = value.matches("\\$\\{[^{}]+\\}") ? value.substring(2, value.length() - 1).strip() : "";
            if (name.isEmpty()) throw err("Unsupported version expression " + value + " in pom.xml."); return new VersionRef(name, null);
        }
        if (value.contains("${")) throw err("Unsupported version expression " + value + " in pom.xml.");
        if (isRange(value)) throw err("Version " + value + " in pom.xml is a version range; cannot change it safely.");
        if (!isPlainVersion(value)) throw err("Unsupported version " + value + " in pom.xml."); return new VersionRef(null, value);
    }
    private static PropertyInfo findProperty(Node project, String name) throws EditException {
        Node properties = child(project, "properties");
        List<Node> matches = properties == null ? List.of() : properties.children.stream().filter(n -> name.equals(n.name)).toList(); if (matches.isEmpty()) {
            throw err("Property ${" + name + "} is not defined in this pom.xml (it may be in another file); cannot change it safely.");
        }
        if (matches.size() > 1) throw err("Property ${" + name + "} is defined more than once in pom.xml."); Node property = matches.get(0);
        String value = text(property); if (value.isEmpty()) throw err("Property ${" + name + "} is empty in pom.xml.");
        if (isRange(value)) throw err("Property ${" + name + "} in pom.xml is a version range; cannot change it safely.");
        if (value.contains("${") || !isPlainVersion(value)) throw err("Property ${" + name + "} in pom.xml is not a plain version."); return new PropertyInfo(property, value);
    }
    private static List<Node> declarations(Node project, ProjectContext context, String pkg, String groupId, String artifactId) throws EditException {
        List<Node> found = new ArrayList<>(); List<String> unresolved = new ArrayList<>(); for (Node dependency : entryDependencies(project)) {
            Match match = matchDependency(dependency, context, groupId, artifactId); if (match.unresolved()) unresolved.add(match.raw());
            else if (match.matched()) found.add(dependency);
        }
        if (found.isEmpty() && !unresolved.isEmpty()) {
            throw err("A dependency uses an unresolved property in <groupId> or <artifactId> (" + String.join(", ", unresolved) + "); cannot tell whether it is " + pkg + ", so it cannot be changed safely.");
        }
        return found;
    }
    private static void checkProfiles(Node project, ProjectContext context, String pkg, Set<String> propertyNames)
            throws EditException {
        String[] coords = splitPackage(pkg); Node profiles = child(project, "profiles"); if (profiles == null) return; for (Node profile : profiles.children) {
            if (!"profile".equals(profile.name)) continue; for (Node dependency : entryDependencies(profile)) {
                Match match = matchDependency(dependency, context, coords[0], coords[1]); if (match.unresolved()) {
                    throw err("A profile declares a dependency with an unresolved property in <groupId> or <artifactId> (" + match.raw() + "); cannot change " + pkg + " safely.");
                }
                if (match.matched()) throw err("Package " + pkg + " is declared in a profile; cannot change it safely.");
            }
            Node properties = child(profile, "properties"); if (properties != null) {
                for (Node property : properties.children) {
                    if (propertyNames.contains(property.name)) {
                        throw err("Property ${" + property.name + "} is also set in a profile; cannot change it safely.");
                    }
                }
            }
        }
    }
    private static List<Node> entryDependencies(Node container) {
        List<Node> found = new ArrayList<>(); Node dependencies = child(container, "dependencies");
        if (dependencies != null) dependencies.children.stream().filter(n -> "dependency".equals(n.name)).forEach(found::add);
        Node management = child(container, "dependencyManagement"); Node managed = management == null ? null : child(management, "dependencies");
        if (managed != null) managed.children.stream().filter(n -> "dependency".equals(n.name)).forEach(found::add); return found;
    }
    private static boolean isManaged(Node dependency) {
        Node dependencies = dependency.parent, management = dependencies == null ? null : dependencies.parent;
        return management != null && "dependencyManagement".equals(management.name) && management.parent != null
                && "project".equals(management.parent.name) && management.parent.parent == null;
    }
    private static List<String> alsoChanges(Node project, ProjectContext context, String pkg, String propertyName)
            throws EditException {
        String reference = "${" + propertyName + "}"; LinkedHashSet<String> packages = new LinkedHashSet<>();
        for (Node dependency : project.stream().filter(n -> "dependency".equals(n.name)).toList()) {
            Node version = child(dependency, "version"), group = child(dependency, "groupId"), artifact = child(dependency, "artifactId");
            if (version == null || group == null || artifact == null || !reference.equals(text(version))) continue;
            String other = resolvedCoordinate(group, context) + ":" + resolvedCoordinate(artifact, context); if (!other.equals(pkg) && !other.equals(":")) packages.add(other);
        }
        return List.copyOf(packages);
    }
    private static String resolvedCoordinate(Node node, ProjectContext context) throws EditException {
        String raw = text(node), resolved = raw.contains("${") ? substitute(raw, context) : raw; return resolved == null ? raw : resolved;
    }
    private static ProjectContext context(Node project) {
        Node parent = child(project, "parent"); String pg = parent == null ? null : textOrNull(child(parent, "groupId"));
        String pa = parent == null ? null : textOrNull(child(parent, "artifactId")); String pv = parent == null ? null : textOrNull(child(parent, "version"));
        String ownGroup = textOrNull(child(project, "groupId")), ownVersion = textOrNull(child(project, "version"));
        Map<String, String> properties = new HashMap<>(); Node propertiesNode = child(project, "properties"); if (propertiesNode != null) {
            for (Node property : propertiesNode.children) { if (property.children.isEmpty()) properties.put(property.name, property.text().strip()); }
        }
        return new ProjectContext(ownGroup != null ? ownGroup : pg, textOrNull(child(project, "artifactId")), ownVersion != null ? ownVersion : pv, pg, pa, pv, properties);
    }
    /** Substitutes ${...} from project/parent coordinates and own properties for at most five rounds; null if stuck. */
    private static String substitute(String raw, ProjectContext context) {
        String value = raw; for (int round = 0; round < 5 && value.contains("${"); round++) {
            Matcher matcher = PLACEHOLDER.matcher(value); StringBuilder result = new StringBuilder(); boolean replaced = false; while (matcher.find()) {
                String expression = matcher.group(1).strip(); String replacement = builtin(expression, context);
                if (replacement == null) replacement = context.properties().get(expression); if (replacement == null) return null;
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement)); replaced = true;
            }
            matcher.appendTail(result); String next = result.toString(); if (!replaced || next.equals(value)) return null; value = next;
        }
        return value.contains("${") ? null : value;
    }
    private static String builtin(String expression, ProjectContext c) {
        return switch (expression) {
            case "project.groupId", "pom.groupId" -> c.groupId();
            case "project.artifactId", "pom.artifactId" -> c.artifactId();
            case "project.version", "pom.version" -> c.version();
            case "project.parent.groupId", "pom.parent.groupId" -> c.parentGroupId();
            case "project.parent.artifactId", "pom.parent.artifactId" -> c.parentArtifactId();
            case "project.parent.version", "pom.parent.version" -> c.parentVersion();
            default -> null;
        };
    }
    private static Match matchDependency(Node dependency, ProjectContext context, String groupId, String artifactId) {
        Node group = child(dependency, "groupId"), artifact = child(dependency, "artifactId");
        if (group == null || artifact == null) return new Match(false, false, ""); String rawGroup = textOrNull(group), rawArtifact = textOrNull(artifact);
        if (rawGroup == null || rawArtifact == null) return new Match(false, true, "?:" + (rawArtifact == null ? "?" : rawArtifact));
        String resolvedGroup = rawGroup.contains("${") ? substitute(rawGroup, context) : rawGroup;
        String resolvedArtifact = rawArtifact.contains("${") ? substitute(rawArtifact, context) : rawArtifact; String raw = rawGroup + ":" + rawArtifact;
        if (resolvedGroup == null || resolvedArtifact == null) return new Match(false, true, raw);
        return new Match(groupId.equals(resolvedGroup) && artifactId.equals(resolvedArtifact), false, raw);
    }
    static List<String> modules(String text) {
        try {
            Parsed parsed = parse(text); LinkedHashSet<String> names = new LinkedHashSet<>(); addModules(parsed.root(), names); Node profiles = child(parsed.root(), "profiles");
            if (profiles != null) for (Node profile : profiles.children) if ("profile".equals(profile.name)) addModules(profile, names); return List.copyOf(names);
        } catch (EditException e) {
            return List.of();
        }
    }
    private static void addModules(Node container, Set<String> names) throws EditException {
        Node modules = child(container, "modules"); if (modules == null) return; for (Node module : modules.children) {
            if ("module".equals(module.name)) {
                String value = text(module); if (!value.isEmpty()) names.add(value);
            }
        }
    }
    static boolean moduleSetsVersion(String text, String pkg) throws EditException {
        String[] coords = splitPackage(pkg); Parsed parsed = parse(text); ProjectContext context = context(parsed.root());
        List<Node> dependencies = entryDependencies(parsed.root()); Node profiles = child(parsed.root(), "profiles");
        if (profiles != null) for (Node profile : profiles.children) if ("profile".equals(profile.name)) dependencies.addAll(entryDependencies(profile));
        List<String> unresolved = new ArrayList<>(); for (Node dependency : dependencies) {
            Match match = matchDependency(dependency, context, coords[0], coords[1]); if (match.unresolved()) unresolved.add(match.raw());
            else if (match.matched() && child(dependency, "version") != null) return true;
        }
        if (!unresolved.isEmpty()) {
            throw err("A dependency uses an unresolved property in <groupId> or <artifactId> (" + String.join(", ", unresolved) + "); cannot tell whether it sets the version of " + pkg + ".");
        }
        return false;
    }
    private static Result addDependencyManagement(String text, Parsed parsed, Node project, String groupId, String artifactId, String newVersion, String unit) throws EditException {
        String eol = eol(text); Node management = child(project, "dependencyManagement"); String block; int offset; String fallbackIndent; if (management == null) {
            String base = projectIndent(text, project), l1 = firstChildIndent(text, project, base + unit); String l2 = l1 + unit, l3 = l2 + unit, l4 = l3 + unit;
            List<String> lines = new ArrayList<>(List.of(l1 + "<dependencyManagement>", l2 + "<dependencies>"));
            lines.addAll(dependencyLines(l3, l4, groupId, artifactId, newVersion)); lines.addAll(List.of(l2 + "</dependencies>", l1 + "</dependencyManagement>"));
            block = String.join(eol, lines); Node anchor = child(project, "dependencies"); if (anchor == null) anchor = child(project, "build"); if (anchor != null) {
                offset = startTag(anchor, text); fallbackIndent = lineIndent(text, offset);
            } else {
                offset = closeTag(project, text); fallbackIndent = base;
            }
        } else {
            Node dependencies = child(management, "dependencies"); if (management.selfClosing || dependencies == null) {
                throw err("The <dependencyManagement> in pom.xml is self-closing or has no <dependencies>; add " + groupId + ":" + artifactId + " by hand.");
            }
            if (dependencies.selfClosing) {
                throw err("The <dependencies> in <dependencyManagement> is self-closing; add " + groupId + ":" + artifactId + " by hand.");
            }
            String depsIndent = lineIndent(text, startTag(dependencies, text));
            String depIndent = firstChildIndent(text, dependencies, depsIndent + unit), fieldIndent = depIndent + unit; boolean inline = false; if (!dependencies.children.isEmpty()) {
                Node first = dependencies.children.get(0); int firstStart = startTag(first, text);
                if (onlyIndentBefore(text, firstStart)) depIndent = lineIndent(text, firstStart); String firstRaw = text.substring(firstStart, first.end);
                inline = firstRaw.indexOf('\n') < 0 && firstRaw.indexOf('\r') < 0; if (!first.children.isEmpty()) {
                    Node firstField = first.children.get(0); fieldIndent = firstField.startTag >= 0 && onlyIndentBefore(text, firstField.startTag)
                            ? lineIndent(text, firstField.startTag) : depIndent + unit;
                }
            }
            block = inline
                    ? depIndent + "<dependency><groupId>" + groupId + "</groupId><artifactId>" + artifactId
                            + "</artifactId><version>" + newVersion + "</version></dependency>"
                    : String.join(eol, dependencyLines(depIndent, fieldIndent, groupId, artifactId, newVersion));
            offset = closeTag(dependencies, text); fallbackIndent = depsIndent;
        }
        String newText = insertBlock(text, offset, block, eol, fallbackIndent); verifyInsert(parsed, newText, groupId, artifactId, newVersion);
        return new Result(newText, "dependencyManagement", List.of());
    }
    private static List<String> dependencyLines(String depIndent, String fieldIndent, String groupId,
            String artifactId, String newVersion) {
        return List.of(depIndent + "<dependency>", fieldIndent + "<groupId>" + groupId + "</groupId>",
                fieldIndent + "<artifactId>" + artifactId + "</artifactId>",
                fieldIndent + "<version>" + newVersion + "</version>", depIndent + "</dependency>");
    }
    private static void verifyReplace(Parsed oldParsed, String newText, Map<String, String> targets, String newValue)
            throws EditException {
        Parsed newParsed = parse(newText); List<Event> oldEvents = oldParsed.events(), newEvents = newParsed.events();
        if (!oldParsed.extras().equals(newParsed.extras()) || oldEvents.size() != newEvents.size()) throw err(VERIFY_FAIL); Set<String> seen = new HashSet<>();
        for (int i = 0; i < oldEvents.size(); i++) {
            Event oldEvent = oldEvents.get(i), newEvent = newEvents.get(i); if (!oldEvent.path().equals(newEvent.path())) throw err(VERIFY_FAIL);
            String expectedOld = targets.get(oldEvent.path()); if (expectedOld == null) {
                if (!oldEvent.value().equals(newEvent.value())) throw err(VERIFY_FAIL);
            } else if (!oldEvent.value().strip().equals(expectedOld) || !newEvent.value().strip().equals(newValue)
                    || !oldEvent.value().replace(expectedOld, newValue).equals(newEvent.value())) {
                throw err("The edit did not set only the intended value; nothing was written.");
            } else {
                seen.add(oldEvent.path());
            }
        }
        if (!seen.equals(targets.keySet())) throw err("The edit did not set the intended value; nothing was written.");
    }
    private static void verifyInsert(Parsed oldParsed, String newText, String groupId, String artifactId, String newVersion) throws EditException {
        Parsed newParsed = parse(newText); List<Event> oldEvents = oldParsed.events(), newEvents = newParsed.events();
        int extra = newEvents.size() - oldEvents.size(); if (!oldParsed.extras().equals(newParsed.extras()) || extra != 3) throw err(VERIFY_FAIL); int prefix = 0;
        while (prefix < oldEvents.size() && oldEvents.get(prefix).equals(newEvents.get(prefix))) prefix++; if (prefix > newEvents.size() - extra) throw err(VERIFY_FAIL);
        for (int i = prefix; i < oldEvents.size(); i++) if (!oldEvents.get(i).equals(newEvents.get(i + extra))) throw err(VERIFY_FAIL);
        List<Event> block = newEvents.subList(prefix, prefix + extra);
        if (!block.get(0).path().endsWith("/groupId[0]") || !block.get(0).value().equals(groupId) || !block.get(1).path().endsWith("/artifactId[0]") || !block.get(1).value().equals(artifactId) || !block.get(2).path().endsWith("/version[0]") || !block.get(2).value().equals(newVersion)) { throw err(VERIFY_FAIL); }
    }
    private static final class Node {
        final String name, path; final Node parent; final List<Node> children = new ArrayList<>(); final StringBuilder directText = new StringBuilder();
        final int startTag, contentStart; final boolean selfClosing; int closeStart = -1, end = -1;
        Node(String name, String path, Node parent, int startTag, int contentStart, boolean selfClosing) {
            this.name = name; this.path = path; this.parent = parent; this.startTag = startTag; this.contentStart = contentStart; this.selfClosing = selfClosing;
        }
        String text() { return directText.toString(); }
        Stream<Node> stream() { return Stream.concat(Stream.of(this), children.stream().flatMap(Node::stream)); }
    }
    private static Parsed parse(String text) throws EditException {
        int[] starts = lineStarts(text); XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false); factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        Deque<Node> stack = new ArrayDeque<>(); List<String> extras = new ArrayList<>(); List<Event> events = new ArrayList<>(); Node root = null; XMLStreamReader reader = null; try {
            reader = factory.createXMLStreamReader(new StringReader(text)); while (reader.hasNext()) {
                int event = reader.next(); if (event == XMLStreamReader.START_ELEMENT) {
                    Location location = reader.getLocation(); int contentStart = offsetAt(starts, location, text.length());
                    int startTag = contentStart > 0 && contentStart <= text.length() && text.charAt(contentStart - 1) == '>'
                            ? text.lastIndexOf('<', contentStart - 1) : -1;
                    String name = reader.getLocalName(); Node parent = stack.peek();
                    String path = parent == null ? name + "[0]" : parent.path + "/" + name + "[" + sameNameIndex(parent, name) + "]";
                    Node node = new Node(name, path, parent, startTag, contentStart, startTag >= 0 && text.substring(startTag, contentStart).endsWith("/>")); if (parent == null) root = node;
                    else parent.children.add(node); stack.push(node);
                } else if (event == XMLStreamReader.END_ELEMENT) {
                    Node node = stack.pop(); if (node.selfClosing) {
                        node.end = node.contentStart;
                    } else {
                        node.end = offsetAt(starts, reader.getLocation(), text.length()); node.closeStart = node.end >= 0 ? text.lastIndexOf('<', Math.max(0, node.end - 1)) : -1;
                    }
                    if (node.children.isEmpty()) events.add(new Event(node.path, node.text()));
                } else if (event == XMLStreamReader.CHARACTERS || event == XMLStreamReader.CDATA) {
                    Node current = stack.peek(); if (current != null) current.directText.append(reader.getText());
                } else if (event == XMLStreamReader.COMMENT) {
                    extras.add("#" + reader.getText());
                } else if (event == XMLStreamReader.PROCESSING_INSTRUCTION) {
                    extras.add("?" + reader.getPITarget() + ":" + reader.getPIData());
                }
            }
        } catch (XMLStreamException e) {
            throw err("Invalid pom.xml: " + oneLine(e.getMessage()));
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // Nothing to release after a read.
                }
            }
        }
        if (root == null) throw err("pom.xml is empty."); return new Parsed(root, extras, events);
    }
    private static int sameNameIndex(Node parent, String name) { int count = 0; for (Node child : parent.children) if (name.equals(child.name)) count++; return count; }
    private static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>(); starts.add(0); for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i); if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') i++; starts.add(i + 1);
            } else if (c == '\n') {
                starts.add(i + 1);
            }
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }
    private static int offsetAt(int[] starts, Location location, int length) { int line = location.getLineNumber(), column = location.getColumnNumber(); if (line < 1 || line > starts.length || column < 1) return -1; int offset = starts[line - 1] + column - 1; return offset > length ? -1 : offset; }
    private static int startTag(Node node, String text) throws EditException {
        int start = node.startTag; String raw = start < 0 ? "" : text.substring(start, Math.min(node.contentStart, text.length()));
        if (node.contentStart <= 0 || node.contentStart > text.length() || text.charAt(node.contentStart - 1) != '>' || !raw.startsWith("<") || !raw.endsWith(">") || !raw.contains(node.name)) {
            throw err("Could not locate <" + node.name + "> in pom.xml; change it by hand.");
        }
        return start;
    }
    private static int closeTag(Node node, String text) throws EditException {
        if (node.selfClosing || node.end <= node.contentStart || node.end > text.length() || node.closeStart < 0 || node.closeStart >= node.end || text.charAt(node.end - 1) != '>') {
            throw err("Could not locate </" + node.name + "> in pom.xml; change it by hand.");
        }
        String raw = text.substring(node.closeStart, node.end); if (!raw.startsWith("</") || !raw.endsWith(">") || !raw.contains(node.name)) {
            throw err("Could not locate </" + node.name + "> in pom.xml; change it by hand.");
        }
        return node.closeStart;
    }
    /** Returns the [start, end) offsets of a leaf element's trimmed value, refusing entities, CDATA and comments. */
    private static int[] tokenRange(Node node, String text) throws EditException {
        int start = node.contentStart; if (!node.children.isEmpty() || node.selfClosing || start <= 0 || start > text.length() || text.charAt(start - 1) != '>') {
            throw err("Could not locate the value of <" + node.name + ">; change it by hand.");
        }
        int next = text.indexOf('<', start); if (next < 0) throw err("Could not locate the end of <" + node.name + ">; change it by hand."); String raw = text.substring(start, next);
        if (!raw.equals(node.text())) throw err("Element <" + node.name + "> contains an entity, CDATA or comment; change it by hand.");
        int first = 0, last = raw.length(); while (first < last && isXmlSpace(raw.charAt(first))) first++;
        while (last > first && isXmlSpace(raw.charAt(last - 1))) last--; if (first == last) throw err("Element <" + node.name + "> has no value.");
        return new int[] {start + first, start + last};
    }
    private static String text(Node node) throws EditException { if (!node.children.isEmpty()) throw err("Element <" + node.name + "> contains child elements; change it by hand."); return node.text().strip(); }
    private static String textOrNull(Node node) { if (node == null || !node.children.isEmpty()) return null; String value = node.text().strip(); return value.isEmpty() ? null : value; }
    private static Node child(Node parent, String name) { if (parent == null) return null; for (Node child : parent.children) if (name.equals(child.name)) return child; return null; }
    private static boolean isRange(String value) { return value.indexOf('[') >= 0 || value.indexOf(']') >= 0 || value.indexOf('(') >= 0 || value.indexOf(')') >= 0 || value.indexOf(',') >= 0; }
    private static boolean isPlainVersion(String value) { return value != null && !value.isEmpty() && value.length() <= 200 && PLAIN_VERSION.matcher(value).matches(); }
    private static String[] splitPackage(String pkg) throws EditException { int colon = pkg == null ? -1 : pkg.indexOf(':'); if (colon <= 0 || colon != pkg.lastIndexOf(':') || colon == pkg.length() - 1) throw err("Package must be groupId:artifactId."); return new String[] {pkg.substring(0, colon), pkg.substring(colon + 1)}; }
    private static String eol(String text) {
        int crlf = 0, lf = 0, cr = 0; for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i); if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') { crlf++; i++; } else cr++;
            } else if (c == '\n') lf++;
        }
        return crlf > 0 && crlf >= lf && crlf >= cr ? "\r\n" : lf > 0 ? "\n" : cr > 0 ? "\r" : "\n";
    }
    /** Derives the indentation unit from parent/child XML element lines only, ignoring comments and text. */
    private static String indentUnit(String text, Node project) {
        Map<String, Integer> counts = new HashMap<>(); collectIndentUnits(text, project, counts);
        String preferred = firstDirectChildIndent(text, project), best = null; int bestCount = 0; for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String key = entry.getKey(); if (!isUniformIndent(key)) continue; if (entry.getValue() > bestCount || (entry.getValue() == bestCount && key.equals(preferred))) {
                best = key; bestCount = entry.getValue();
            }
        }
        return best != null ? best : preferred != null ? preferred : "  ";
    }
    private static void collectIndentUnits(String text, Node parent, Map<String, Integer> counts) {
        String parentIndent = parent.startTag >= 0 && onlyIndentBefore(text, parent.startTag) ? lineIndent(text, parent.startTag) : null; for (Node child : parent.children) {
            if (parentIndent != null && child.startTag >= 0 && onlyIndentBefore(text, child.startTag)) {
                String childIndent = lineIndent(text, child.startTag); if (childIndent.length() > parentIndent.length() && childIndent.startsWith(parentIndent))
                    counts.merge(childIndent.substring(parentIndent.length()), 1, Integer::sum);
            }
            collectIndentUnits(text, child, counts);
        }
    }
    private static String firstDirectChildIndent(String text, Node project) { for (Node child : project.children) if (child.startTag >= 0 && onlyIndentBefore(text, child.startTag)) { String indent = lineIndent(text, child.startTag); if (!indent.isEmpty()) return indent; } return null; }
    private static boolean isUniformIndent(String value) { return !value.isEmpty() && (value.charAt(0) == ' ' || value.charAt(0) == '\t') && value.chars().allMatch(c -> c == value.charAt(0)); }
    private static String projectIndent(String text, Node project) { if (project.startTag < 0) return ""; String before = text.substring(lineStart(text, project.startTag), project.startTag); return onlyWhitespace(before) ? before : ""; }
    private static String firstChildIndent(String text, Node parent, String fallback) { for (Node child : parent.children) if (child.startTag >= 0 && onlyIndentBefore(text, child.startTag)) return lineIndent(text, child.startTag); return fallback; }
    private static int lineStart(String text, int offset) { int i = offset; while (i > 0 && text.charAt(i - 1) != '\n' && text.charAt(i - 1) != '\r') i--; return i; }
    private static String lineIndent(String text, int offset) { int start = lineStart(text, offset), i = start; while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) i++; return text.substring(start, i); }
    private static boolean onlyIndentBefore(String text, int offset) { return onlyWhitespace(text.substring(lineStart(text, offset), offset)); }
    private static boolean onlyWhitespace(String text) { return text.chars().allMatch(c -> c == ' ' || c == '\t'); }
    private static boolean isXmlSpace(char c) { return c == ' ' || c == '\t' || c == '\r' || c == '\n'; }
    private static String oneLine(String message) { return message == null || message.isBlank() ? "Unknown error" : message.replaceAll("\\R+", " ").strip(); }
}
