package dev.patchproof.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Runs external commands with an explicit argument list (no shell), a minimal environment (no inherited secrets),
 * a timeout, and output appended to a log file.
 */
@Component
public class CommandRunner {

    public record Result(int exitCode, boolean timedOut, Duration duration) {
        public boolean ok() {
            return exitCode == 0 && !timedOut;
        }
    }

    private static final List<String> PASSTHROUGH_ENV = List.of("PATH", "HOME", "JAVA_HOME", "LANG", "TMPDIR",
            "DOCKER_HOST", "DOCKER_CONFIG");

    public Result run(List<String> command, Path workingDir, Path logFile, Duration timeout) {
        return run(command, workingDir, logFile, timeout, Map.of(), null);
    }

    /**
     * @param onTimeout extra cleanup when the timeout fires (for example killing a container)
     */
    public Result run(List<String> command, Path workingDir, Path logFile, Duration timeout,
                      Map<String, String> extraEnv, Runnable onTimeout) {
        Instant start = Instant.now();
        try {
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, "\n$ " + String.join(" ", redact(command)) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            ProcessBuilder pb = new ProcessBuilder(command).directory(workingDir.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            Map<String, String> env = pb.environment();
            Map<String, String> inherited = Map.copyOf(env);
            env.clear();
            for (String key : PASSTHROUGH_ENV) {
                if (inherited.containsKey(key)) env.put(key, inherited.get(key));
            }
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.putAll(extraEnv);
            Process process = pb.start();
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                if (onTimeout != null) onTimeout.run();
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
                Files.writeString(logFile, "\n[patchproof] command timed out after " + timeout + "\n",
                        StandardOpenOption.APPEND);
                return new Result(-1, true, Duration.between(start, Instant.now()));
            }
            return new Result(process.exitValue(), false, Duration.between(start, Instant.now()));
        } catch (IOException e) {
            throw new IllegalStateException("could not run " + command.getFirst() + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while running " + command.getFirst(), e);
        }
    }

    /** Never write authorization headers to logs. */
    private static List<String> redact(List<String> command) {
        return command.stream().map(a -> a.toLowerCase().contains("authorization") ? "http.extraHeader=<redacted>" : a)
                .toList();
    }
}
