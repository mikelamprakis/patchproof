package dev.patchproof.exec;

import dev.patchproof.config.PatchProofProperties;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Runs repository code (dependency resolution, builds, tests). Repository code is untrusted: in "docker" mode
 * each step runs in a throwaway container that sees only the working copy and a Maven cache volume, gets no
 * credentials or host environment, and is limited in CPU, memory and processes.
 */
@Component
public class BuildRunner {

    private final CommandRunner commands;
    private final PatchProofProperties.Runner props;

    public BuildRunner(CommandRunner commands, PatchProofProperties properties) {
        this.commands = commands;
        this.props = properties.runner();
    }

    public String mode() {
        return props.mode();
    }

    public CommandRunner.Result run(Path workingCopy, List<String> command, Path log, Duration timeout) {
        if (command.isEmpty()) throw new IllegalArgumentException("empty build command");
        if (!"docker".equals(props.mode())) {
            return commands.run(command, workingCopy, log, timeout);
        }
        String name = "pp-" + UUID.randomUUID().toString().substring(0, 12);
        List<String> docker = new ArrayList<>(List.of("docker", "run", "--rm", "--name", name,
                "--cpus", props.cpus(), "--memory", props.memory(), "--pids-limit", "1024",
                "--security-opt", "no-new-privileges",
                "-v", workingCopy.toAbsolutePath() + ":/workspace",
                "-v", props.cacheVolume() + ":/root/.m2",
                "-w", "/workspace", props.image()));
        docker.addAll(command);
        return commands.run(docker, workingCopy, log, timeout, java.util.Map.of(),
                () -> commands.run(List.of("docker", "kill", name), workingCopy, log, Duration.ofSeconds(30)));
    }

    /** Splits an operator-configured build command into arguments; no shell is involved. */
    public static List<String> parse(String command) {
        List<String> args = List.of(command.trim().split("\\s+"));
        if (args.isEmpty() || args.getFirst().isBlank()) throw new IllegalArgumentException("empty build command");
        return args;
    }
}
