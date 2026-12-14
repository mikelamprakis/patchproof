package dev.patchproof.remediation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Changes dependency versions in a Maven project's pom.xml files by editing the text in place, so the diff a
 * reviewer sees touches only the relevant lines (no re-serialised XML).
 *
 * <p>Supported: literal versions and {@code ${property}} versions in {@code <dependencies>} or
 * {@code <dependencyManagement>}; overriding a property inherited from an external parent or BOM; pinning a
 * transitive dependency in {@code <dependencyManagement>} of the top-most pom in the repository that the
 * affected modules inherit from. Declarations inside {@code <build>}, {@code <profiles>} and comments are ignored.
 */
public final class MavenPomEditor {

    public enum Strategy { VERSION_LITERAL, VERSION_PROPERTY, PROPERTY_OVERRIDE, MANAGED_PIN }

    public record Edit(Path pom, Strategy strategy, String detail) {}

    private record Span(int start, int end) {
        boolean contains(int i) {
            return i >= start && i < end;
        }
    }

    private record Block(int start, int end, String groupId, String artifactId, String version, int versionStart,
                         int versionEnd, boolean managed) {}

    private static final Pattern DEPENDENCY = Pattern.compile("(?s)<dependency>(.*?)</dependency>");
    private static final Pattern VERSION = Pattern.compile("<version>\\s*([^<]*?)\\s*</version>");
    private static final Pattern PROPERTY_REF = Pattern.compile("\\$\\{([^}]+)}");

    private final Path root;
    private final Map<Path, String> poms = new LinkedHashMap<>();
    private final Set<Path> changed = new LinkedHashSet<>();

    private MavenPomEditor(Path root) {
        this.root = root;
    }

    public static MavenPomEditor load(Path root) {
        var editor = new MavenPomEditor(root);
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> p.getFileName().toString().equals("pom.xml"))
                    .filter(p -> root.relativize(p).toString().split("[/\\\\]").length < 12)
                    .filter(p -> !root.relativize(p).toString().matches("(?:.*/)?(target|\\.git|node_modules)/.*"))
                    .sorted()
                    .forEach(p -> editor.poms.put(p, read(p)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!editor.poms.containsKey(root.resolve("pom.xml"))) {
            throw new IllegalStateException("no pom.xml at the project root " + root);
        }
        return editor;
    }

    public Path rootPom() {
        return root.resolve("pom.xml");
    }

    public List<Path> changedFiles() {
        return List.copyOf(changed);
    }

    public String text(Path pom) {
        return poms.get(pom);
    }

    /**
     * Updates every declaration of groupId:artifactId whose version resolves to {@code from}.
     * Returns no edits when the dependency is not declared in the repository (it is transitive or managed by an
     * external parent/BOM), in which case callers pin it instead.
     */
    public List<Edit> setDeclaredVersion(String groupId, String artifactId, String from, String to) {
        List<Edit> edits = new ArrayList<>();
        Set<String> doneProperties = new LinkedHashSet<>();
        for (Path pom : List.copyOf(poms.keySet())) {
            // Re-read blocks after each edit since offsets move.
            boolean again = true;
            while (again) {
                again = false;
                for (Block b : blocks(pom)) {
                    if (!b.groupId().equals(groupId) || !b.artifactId().equals(artifactId) || b.version() == null) continue;
                    Matcher ref = PROPERTY_REF.matcher(b.version());
                    String where = b.managed() ? "dependencyManagement" : "dependencies";
                    if (ref.matches()) {
                        String property = ref.group(1);
                        if (!doneProperties.add(property)) continue;
                        Optional<Path> definedIn = propertyOwner(pom, property);
                        if (definedIn.isPresent()) {
                            String value = propertyValue(definedIn.get(), property).orElse("");
                            if (!value.equals(from)) {
                                continue;
                            }
                            setProperty(definedIn.get(), property, to);
                            edits.add(new Edit(definedIn.get(), Strategy.VERSION_PROPERTY,
                                    "property " + property + " (used in " + where + " of " + rel(pom) + ")"));
                        } else {
                            addProperty(rootPom(), property, to);
                            edits.add(new Edit(rootPom(), Strategy.PROPERTY_OVERRIDE,
                                    "overrides inherited property " + property));
                        }
                        again = true;
                        break;
                    } else if (b.version().equals(from)) {
                        replace(pom, b.versionStart(), b.versionEnd(), to);
                        edits.add(new Edit(pom, Strategy.VERSION_LITERAL, where));
                        again = true;
                        break;
                    }
                }
            }
        }
        return edits;
    }

    /** Pins a transitive dependency in the dependencyManagement of {@code pom}. */
    public Edit pinManaged(Path pom, String groupId, String artifactId, String version, String comment) {
        String text = poms.get(pom);
        String unit = indentUnit(text);
        String block = "<dependency>\n"
                + "{i}" + unit + "<groupId>" + groupId + "</groupId>\n"
                + "{i}" + unit + "<artifactId>" + artifactId + "</artifactId>\n"
                + "{i}" + unit + "<version>" + version + "</version>\n"
                + "{i}</dependency>";
        String safeComment = comment.replace("--", "-");
        Optional<Span> dm = firstSpan(text, "dependencyManagement", ignored(text));
        if (dm.isPresent()) {
            int deps = text.indexOf("<dependencies>", dm.get().start());
            if (deps >= 0 && deps < dm.get().end()) {
                String indent = lineIndent(text, deps) + unit;
                String insert = "\n" + indent + "<!-- " + safeComment + " -->\n" + indent + block.replace("{i}", indent);
                int at = deps + "<dependencies>".length();
                poms.put(pom, text.substring(0, at) + insert + text.substring(at));
                changed.add(pom);
                return new Edit(pom, Strategy.MANAGED_PIN, "added to existing dependencyManagement");
            }
        }
        int anchor = topLevelIndex(text, "<dependencies>");
        if (anchor < 0) anchor = topLevelIndex(text, "<build>");
        if (anchor < 0) anchor = text.lastIndexOf("</project>");
        int lineStart = text.lastIndexOf('\n', anchor) + 1;
        String indent = anchor == text.lastIndexOf("</project>") ? unit : lineIndent(text, anchor);
        String i1 = indent + unit;
        String i2 = i1 + unit;
        String section = indent + "<dependencyManagement>\n"
                + i1 + "<dependencies>\n"
                + i2 + "<!-- " + safeComment + " -->\n"
                + i2 + block.replace("{i}", i2) + "\n"
                + i1 + "</dependencies>\n"
                + indent + "</dependencyManagement>\n\n";
        poms.put(pom, text.substring(0, lineStart) + section + text.substring(lineStart));
        changed.add(pom);
        return new Edit(pom, Strategy.MANAGED_PIN, "added dependencyManagement section");
    }

    /**
     * The top-most pom in this repository that the module with the given artifactId inherits from (itself when
     * its parent is outside the repository). Falls back to the root pom.
     */
    public Path inheritanceRoot(String moduleArtifactId) {
        Path pom = byArtifactId(moduleArtifactId).orElse(rootPom());
        Set<Path> seen = new LinkedHashSet<>();
        while (seen.add(pom)) {
            Optional<String> parent = parentArtifactId(poms.get(pom));
            if (parent.isEmpty()) return pom;
            Optional<Path> parentPom = byArtifactId(parent.get());
            if (parentPom.isEmpty()) return pom;
            pom = parentPom.get();
        }
        return pom;
    }

    public void save() {
        for (Path p : changed) {
            try {
                Files.writeString(p, poms.get(p));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    private List<Block> blocks(Path pom) {
        String text = poms.get(pom);
        List<Span> ignored = ignored(text);
        Optional<Span> dm = firstSpan(text, "dependencyManagement", ignored);
        List<Block> out = new ArrayList<>();
        Matcher m = DEPENDENCY.matcher(text);
        while (m.find()) {
            int start = m.start();
            if (ignored.stream().anyMatch(s -> s.contains(start))) continue;
            String inner = m.group(1);
            String g = tag(inner, "groupId");
            String a = tag(inner, "artifactId");
            Matcher v = VERSION.matcher(inner);
            String version = null;
            int vs = -1;
            int ve = -1;
            if (v.find()) {
                version = v.group(1);
                vs = m.start(1) + v.start(1);
                ve = m.start(1) + v.end(1);
            }
            out.add(new Block(start, m.end(), g, a, version, vs, ve, dm.isPresent() && dm.get().contains(start)));
        }
        return out;
    }

    private Optional<Path> propertyOwner(Path pom, String property) {
        if (propertyValue(pom, property).isPresent()) return Optional.of(pom);
        Set<Path> seen = new LinkedHashSet<>();
        Path current = pom;
        while (seen.add(current)) {
            Optional<String> parent = parentArtifactId(poms.get(current));
            if (parent.isEmpty()) break;
            Optional<Path> parentPom = byArtifactId(parent.get());
            if (parentPom.isEmpty()) break;
            current = parentPom.get();
            if (propertyValue(current, property).isPresent()) return Optional.of(current);
        }
        return Optional.empty();
    }

    private Optional<String> propertyValue(Path pom, String property) {
        String text = poms.get(pom);
        Optional<Span> props = firstSpan(text, "properties", ignored(text));
        if (props.isEmpty()) return Optional.empty();
        Matcher m = propertyPattern(property).matcher(text.substring(props.get().start(), props.get().end()));
        return m.find() ? Optional.of(m.group(1).trim()) : Optional.empty();
    }

    private void setProperty(Path pom, String property, String value) {
        String text = poms.get(pom);
        Span props = firstSpan(text, "properties", ignored(text)).orElseThrow();
        Matcher m = propertyPattern(property).matcher(text);
        m.region(props.start(), props.end());
        if (!m.find()) throw new IllegalStateException("property " + property + " not found");
        replace(pom, m.start(1), m.end(1), value);
    }

    private void addProperty(Path pom, String property, String value) {
        String text = poms.get(pom);
        String unit = indentUnit(text);
        Optional<Span> props = firstSpan(text, "properties", ignored(text));
        if (props.isPresent()) {
            int open = props.get().start() + "<properties>".length();
            String indent = lineIndent(text, props.get().start()) + unit;
            poms.put(pom, text.substring(0, open) + "\n" + indent + "<" + property + ">" + value + "</" + property + ">"
                    + text.substring(open));
        } else {
            int anchor = topLevelIndex(text, "<dependencyManagement>");
            if (anchor < 0) anchor = topLevelIndex(text, "<dependencies>");
            if (anchor < 0) anchor = text.lastIndexOf("</project>");
            int lineStart = text.lastIndexOf('\n', anchor) + 1;
            String indent = unit;
            poms.put(pom, text.substring(0, lineStart) + indent + "<properties>\n" + indent + unit + "<" + property + ">"
                    + value + "</" + property + ">\n" + indent + "</properties>\n\n" + text.substring(lineStart));
        }
        changed.add(pom);
    }

    private void replace(Path pom, int start, int end, String value) {
        String text = poms.get(pom);
        poms.put(pom, text.substring(0, start) + value + text.substring(end));
        changed.add(pom);
    }

    private Optional<Path> byArtifactId(String artifactId) {
        return poms.entrySet().stream().filter(e -> ownArtifactId(e.getValue()).map(artifactId::equals).orElse(false))
                .map(Map.Entry::getKey).findFirst();
    }

    private static Optional<String> ownArtifactId(String text) {
        List<Span> ignored = ignored(text);
        Matcher m = Pattern.compile("<artifactId>\\s*([^<]+?)\\s*</artifactId>").matcher(text);
        while (m.find()) {
            int at = m.start();
            if (ignored.stream().noneMatch(s -> s.contains(at)) && !insideAny(text, at, "dependencyManagement", "dependencies")) {
                return Optional.of(m.group(1));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> parentArtifactId(String text) {
        Matcher m = Pattern.compile("(?s)<parent>(.*?)</parent>").matcher(text);
        return m.find() ? Optional.ofNullable(tag(m.group(1), "artifactId")) : Optional.empty();
    }

    private static boolean insideAny(String text, int index, String... tags) {
        for (String t : tags) {
            int open = text.lastIndexOf("<" + t + ">", index);
            int close = text.lastIndexOf("</" + t + ">", index);
            if (open >= 0 && open > close) return true;
        }
        return false;
    }

    /** Regions whose dependency and property declarations are not considered: comments, build, profiles, parent. */
    private static List<Span> ignored(String text) {
        List<Span> spans = new ArrayList<>();
        Matcher c = Pattern.compile("(?s)<!--.*?-->").matcher(text);
        while (c.find()) spans.add(new Span(c.start(), c.end()));
        for (String t : List.of("build", "profiles", "parent", "reporting")) {
            Matcher m = Pattern.compile("(?s)<" + t + ">.*?</" + t + ">").matcher(text);
            while (m.find()) {
                int s = m.start();
                if (spans.stream().noneMatch(x -> x.contains(s))) spans.add(new Span(m.start(), m.end()));
            }
        }
        return spans;
    }

    private static Optional<Span> firstSpan(String text, String tag, List<Span> ignored) {
        Matcher m = Pattern.compile("(?s)<" + tag + ">.*?</" + tag + ">").matcher(text);
        while (m.find()) {
            int s = m.start();
            if (ignored.stream().noneMatch(x -> x.contains(s))) return Optional.of(new Span(m.start(), m.end()));
        }
        return Optional.empty();
    }

    /** Index of a tag that is a direct child of the project (not in ignored regions or dependencyManagement). */
    private static int topLevelIndex(String text, String tag) {
        List<Span> ignored = ignored(text);
        Optional<Span> dm = firstSpan(text, "dependencyManagement", ignored);
        int i = text.indexOf(tag);
        while (i >= 0) {
            int at = i;
            boolean skip = ignored.stream().anyMatch(s -> s.contains(at)) || dm.map(s -> s.contains(at)).orElse(false);
            if (!skip) return i;
            i = text.indexOf(tag, i + 1);
        }
        return -1;
    }

    private static Pattern propertyPattern(String property) {
        String q = Pattern.quote(property);
        return Pattern.compile("<" + q + ">([^<]*)</" + q + ">");
    }

    private static String tag(String inner, String name) {
        Matcher m = Pattern.compile("<" + name + ">\\s*([^<]*?)\\s*</" + name + ">").matcher(inner);
        return m.find() ? m.group(1) : null;
    }

    private static String lineIndent(String text, int index) {
        int lineStart = text.lastIndexOf('\n', index) + 1;
        int i = lineStart;
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) i++;
        return text.substring(lineStart, i);
    }

    private static String indentUnit(String text) {
        Matcher m = Pattern.compile("\n([ \\t]+)<modelVersion>").matcher(text);
        return m.find() ? m.group(1) : "  ";
    }

    private String rel(Path p) {
        return root.relativize(p).toString();
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
