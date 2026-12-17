package dev.patchproof.inventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the projects of one kind inside a repository: the root and matching folders (monorepos such as backend/ +
 * frontend/). Folders below a found project are part of it, unless they stand alone.
 */
public final class ProjectLocator {

    public static final int MAX_DEPTH = 3;
    private static final Pattern DIR = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");
    private static final Pattern SKIP = Pattern.compile("(?:^|.*/)(target|node_modules|\\.git|\\.mvn|src|\\.venv|venv|dist|build|vendor)(/.*)?");

    private ProjectLocator() {}

    /** Relative folders, shallowest first; "" is the root. standsAlone: kept although it is below another project. */
    public static List<String> find(Path repo, Predicate<Path> isProject, Predicate<Path> standsAlone) throws IOException {
        List<String> dirs;
        try (Stream<Path> files = Files.walk(repo, MAX_DEPTH)) {
            dirs = files.filter(Files::isDirectory)
                    .filter(p -> !p.equals(repo))
                    .map(p -> repo.relativize(p).toString().replace('\\', '/'))
                    .filter(d -> !SKIP.matcher(d).matches() && DIR.matcher(d).matches())
                    .filter(d -> isProject.test(repo.resolve(d)))
                    .sorted(Comparator.comparingInt((String d) -> d.split("/").length).thenComparing(d -> d))
                    .toList();
        }
        List<String> projects = new ArrayList<>();
        if (isProject.test(repo)) projects.add("");
        for (String d : dirs) {
            if (projects.stream().noneMatch(p -> p.isEmpty() || d.startsWith(p + "/")) || standsAlone.test(repo.resolve(d))) projects.add(d);
        }
        return projects;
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
