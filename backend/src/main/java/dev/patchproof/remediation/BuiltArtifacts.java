package dev.patchproof.remediation;

import dev.patchproof.remediation.RemediationModel.Artifact;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/** The jars and wars a Maven build left in its target folders, with their SHA-256 digests. */
public final class BuiltArtifacts {

    private BuiltArtifacts() {}

    /** Artifacts of {@code project}, with paths relative to {@code workingCopy}. */
    public static List<Artifact> list(Path workingCopy, Path project) throws IOException {
        List<Artifact> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(project, 4)) {
            for (Path p : files.filter(f -> f.getParent() != null && f.getParent().getFileName().toString().equals("target"))
                    .filter(f -> f.toString().endsWith(".jar") || f.toString().endsWith(".war"))
                    .filter(f -> !f.toString().matches(".*-(sources|javadoc|tests)\\.jar$")).sorted().toList()) {
                out.add(new Artifact(workingCopy.relativize(p).toString(), sha256(p), Files.size(p)));
            }
        }
        return out;
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), md)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether "java -jar" can start it. */
    public static boolean runnable(Path jar) {
        try (JarFile f = new JarFile(jar.toFile())) {
            return f.getManifest() != null && f.getManifest().getMainAttributes().getValue("Main-Class") != null;
        } catch (IOException e) {
            return false;
        }
    }
}
