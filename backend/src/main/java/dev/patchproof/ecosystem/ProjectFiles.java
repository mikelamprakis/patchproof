package dev.patchproof.ecosystem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads and writes files of an untrusted project outside the sandbox. A repository may contain symbolic links that
 * point anywhere on this machine, so links are never followed.
 */
public final class ProjectFiles {

    private static final long MAX_BYTES = 64L * 1024 * 1024;

    private ProjectFiles() {}

    /** A plain file that really is inside the project. */
    public static boolean exists(Path project, String name) {
        Path file = project.resolve(name).normalize();
        try {
            return file.startsWith(project.normalize()) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    && file.toRealPath().startsWith(project.toRealPath()) && Files.size(file) <= MAX_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    public static String read(Path project, String name) throws IOException {
        if (!exists(project, name)) throw new IOException(name + " is missing, too large or not a plain file");
        return Files.readString(project.resolve(name), StandardCharsets.UTF_8);
    }

    public static void write(Path project, String name, String content) throws IOException {
        Path file = project.resolve(name).normalize();
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !exists(project, name)) throw new IOException(name + " is not a plain file");
        if (!file.startsWith(project.normalize()) || !file.getParent().toRealPath().startsWith(project.toRealPath())) {
            throw new IOException(name + " is outside the project");
        }
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /** The current content of some files; null for those that do not exist. */
    static Map<String, String> save(Path project, Iterable<String> names) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String n : names) out.put(n, exists(project, n) ? read(project, n) : null);
        return out;
    }

    static void restore(Path project, Map<String, String> saved) throws IOException {
        for (var e : saved.entrySet()) {
            if (e.getValue() == null) Files.deleteIfExists(project.resolve(e.getKey()));
            else write(project, e.getKey(), e.getValue());
        }
    }
}
