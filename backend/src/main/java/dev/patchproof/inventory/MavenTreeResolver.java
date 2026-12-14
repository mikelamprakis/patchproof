package dev.patchproof.inventory;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Resolves a working copy's full multi-module dependency tree with maven-dependency-plugin, inside the build
 * sandbox (repository code and plugins are untrusted), and returns one JSON tree per module.
 */
@Component
public class MavenTreeResolver {

    public static final String TREE_FILE = "target/patchproof-dependency-tree.json";

    public record Result(boolean ok, boolean timedOut, List<JsonNode> modules) {}

    private final BuildRunner runner;
    private final ObjectMapper json;
    private final PatchProofProperties.Remediation props;

    public MavenTreeResolver(BuildRunner runner, ObjectMapper json, PatchProofProperties properties) {
        this.runner = runner;
        this.json = json;
        this.props = properties.remediation();
    }

    public static boolean isMavenProject(Path workingCopy) {
        return Files.isRegularFile(workingCopy.resolve("pom.xml"));
    }

    public Result resolve(Path workingCopy, Path log) throws IOException {
        var result = runner.run(workingCopy, List.of("mvn", "-B", "-ntp", "-q",
                "org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree", "-DoutputType=json",
                "-DoutputFile=" + TREE_FILE), log, props.resolveTimeout());
        if (!result.ok()) return new Result(false, result.timedOut(), List.of());
        List<JsonNode> trees = new ArrayList<>();
        try (Stream<Path> files = Files.walk(workingCopy, 6)) {
            for (Path p : files.filter(f -> f.endsWith(TREE_FILE)).sorted().toList()) {
                trees.add(json.readTree(p.toFile()));
            }
        }
        return new Result(!trees.isEmpty(), false, trees);
    }
}
