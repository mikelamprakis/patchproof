package dev.patchproof.exec;

import dev.patchproof.config.PatchProofProperties;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Runs repository code (dependency resolution, builds, tests). Repository code is untrusted: in "docker" mode
 * each step runs in a throwaway container that sees only the working copy and a download cache volume, gets no
 * credentials or host environment, and is limited in CPU, memory and processes.
 */
@Component
public class BuildRunner {

    /**
     * Where a tool runs in docker mode: its image, the volume that keeps downloads between runs, and variables.
     * dockerEnv holds paths that only make sense inside the container.
     */
    public record Sandbox(String image, String cacheVolume, String cachePath, Map<String, String> env, Map<String, String> dockerEnv) {}

    private static final String LABEL = "patchproof.folder";

    private final CommandRunner commands;
    private final PatchProofProperties.Runner props;
    private final Path workDir;

    public BuildRunner(CommandRunner commands, PatchProofProperties properties) {
        this.commands = commands;
        this.props = properties.runner();
        this.workDir = Path.of(properties.workDir()).toAbsolutePath().normalize();
    }

    public String mode() {
        return props.mode();
    }

    /**
     * Stops containers that still work in this folder because the server that started them was killed. Call it
     * before doing the work again.
     */
    public void stopLeftovers(Path folder, Path log) {
        if (!"docker".equals(props.mode())) return;
        var found = commands.capture(List.of("docker", "ps", "-q", "--filter", "label=" + LABEL, "--format", "{{.ID}} {{.Label \"" + LABEL + "\"}}"),
                null, Duration.ofSeconds(30), 100_000);
        String root = label(folder);
        for (String line : found.out().split("\\R")) {
            String[] parts = line.split(" ", 2);
            if (parts.length == 2 && (parts[1].equals(root) || parts[1].startsWith(root + "/"))) {
                commands.run(List.of("docker", "rm", "-f", parts[0]), folder.getParent(), log, Duration.ofSeconds(30));
            }
        }
    }

    private static String label(Path folder) {
        return folder.toAbsolutePath().normalize().toString();
    }

    /** Runs a Maven command. */
    public CommandRunner.Result run(Path workingCopy, List<String> command, Path log, Duration timeout) {
        return run(new Sandbox(props.image(), props.cacheVolume(), "/root/.m2", Map.of(), Map.of()), workingCopy, command, log, timeout);
    }

    public CommandRunner.Result run(Sandbox sandbox, Path workingCopy, List<String> command, Path log, Duration timeout) {
        if (command.isEmpty()) throw new IllegalArgumentException("empty build command");
        if (!"docker".equals(props.mode())) {
            return commands.run(command, workingCopy, log, timeout, sandbox.env(), null);
        }
        String name = "pp-" + UUID.randomUUID().toString().substring(0, 12);
        List<String> docker = new ArrayList<>(List.of("docker", "run", "--rm", "--name", name,
                "--label", LABEL + "=" + label(workingCopy),
                "--cpus", props.cpus(), "--memory", props.memory(), "--pids-limit", "1024",
                "--security-opt", "no-new-privileges",
                "-v", sandbox.cacheVolume() + ":" + sandbox.cachePath()));
        sandbox.env().forEach((k, v) -> docker.addAll(List.of("-e", k + "=" + v)));
        sandbox.dockerEnv().forEach((k, v) -> docker.addAll(List.of("-e", k + "=" + v)));
        docker.addAll(workspaceMount(workingCopy));
        docker.addAll(List.of("-w", "/workspace", sandbox.image()));
        docker.addAll(command);
        return commands.run(docker, workingCopy, log, timeout, java.util.Map.of(),
                () -> commands.run(List.of("docker", "kill", name), workingCopy, log, Duration.ofSeconds(30)));
    }

    /**
     * The working copy, mounted at /workspace. Normally a bind mount of its path. When PatchProof runs in a
     * container (work-volume set), that path exists only inside PatchProof's container, so the build container
     * mounts the matching sub-folder of the shared work volume instead (Docker 26+).
     */
    List<String> workspaceMount(Path workingCopy) {
        return mount(workingCopy, "/workspace", false);
    }

    /** Docker arguments that mount one folder of the work directory at {@code target}. */
    public List<String> mount(Path folder, String target, boolean readOnly) {
        Path dir = folder.toAbsolutePath().normalize();
        String volume = props.workVolume();
        if (volume == null || volume.isBlank()) {
            return List.of("-v", dir + ":" + target + (readOnly ? ":ro" : ""));
        }
        if (!dir.startsWith(workDir) || dir.equals(workDir)) {
            throw new IllegalArgumentException("working copy " + dir + " is outside the work directory " + workDir);
        }
        String subpath = workDir.relativize(dir).toString().replace('\\', '/');
        return List.of("--mount", "type=volume,src=" + volume + ",dst=" + target + ",volume-subpath=" + subpath
                + (readOnly ? ",readonly" : ""));
    }

    /** Splits an operator-configured build command into arguments; no shell is involved. */
    public static List<String> parse(String command) {
        List<String> args = List.of(command.trim().split("\\s+"));
        if (args.isEmpty() || args.getFirst().isBlank()) throw new IllegalArgumentException("empty build command");
        return args;
    }
}
