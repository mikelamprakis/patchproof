package dev.patchproof.inventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the Maven project inside a repository: the root pom.xml, or else the shallowest pom.xml in a subfolder
 * (monorepos such as backend/ + frontend/). Nested poms below a found project are its modules, not other projects.
 */
public final class MavenProjectLocator {

    public static final int MAX_DEPTH = 3;
    private static final Pattern DIR = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");
    private static final Pattern SKIP = Pattern.compile("(?:^|.*/)(target|node_modules|\\.git|\\.mvn|src)(/.*)?");

    /** dir is "" for the root, null when no Maven project was found; others lists further top-level projects. */
    public record Detection(String dir, List<String> others) {}

    private MavenProjectLocator() {}

    public static Detection detect(Path repo) throws IOException {
        if (Files.isRegularFile(repo.resolve("pom.xml"))) return new Detection("", List.of());
        List<String> dirs;
        try (Stream<Path> files = Files.walk(repo, MAX_DEPTH + 1)) {
            dirs = files.filter(p -> p.getFileName().toString().equals("pom.xml") && Files.isRegularFile(p))
                    .map(p -> repo.relativize(p.getParent()).toString().replace('\\', '/'))
                    .filter(d -> !d.isEmpty() && !SKIP.matcher(d).matches() && DIR.matcher(d).matches())
                    .sorted(Comparator.comparingInt((String d) -> d.split("/").length).thenComparing(d -> d))
                    .toList();
        }
        List<String> projects = new ArrayList<>();
        for (String d : dirs) {
            if (projects.stream().noneMatch(p -> d.startsWith(p + "/"))) projects.add(d);
        }
        if (projects.isEmpty()) return new Detection(null, List.of());
        return new Detection(projects.getFirst(), List.copyOf(projects.subList(1, projects.size())));
    }

    /** Checks an operator-supplied folder: relative, no "..", plain path characters. "" or null means the root. */
    public static String validDir(String dir) {
        if (dir == null) return null;
        String d = dir.strip().replaceAll("^/+|/+$", "");
        if (d.isEmpty()) return "";
        if (!DIR.matcher(d).matches() || d.split("/").length > 6 || List.of(d.split("/")).contains("..")
                || List.of(d.split("/")).contains(".")) {
            throw new IllegalArgumentException("projectDir must be a relative folder such as backend or services/api");
        }
        return d;
    }

    /** The project folder inside a working copy, refusing anything that would leave it. */
    public static Path resolve(Path workingCopy, String dir) {
        Path root = workingCopy.toAbsolutePath().normalize();
        Path project = root.resolve(validDir(dir) == null ? "" : validDir(dir)).normalize();
        if (!project.startsWith(root)) throw new IllegalArgumentException("project folder escapes the repository");
        return project;
    }
}
