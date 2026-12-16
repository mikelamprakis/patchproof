package dev.patchproof.integration;

import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.CommandRunner;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One throwaway test environment: a private Docker network, the services on it, and a probe container that makes
 * the requests from inside. No port is published on the host. The network has no internet access unless the setup
 * allows it. Repository code gets no credentials, no capabilities, and CPU, memory and process limits.
 */
final class ContainerEnvironment implements AutoCloseable {

    static final String PROBE = "patchproof-probe";
    static final String LABEL = "patchproof.integration";
    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final int MAX_BODY = 1_000_000;

    record Limits(String image, String cpus, String memory, Duration requestTimeout, Duration pullTimeout) {}

    /** status is null when no response arrived; error then says why. */
    record Response(Integer status, String body, String error) {}

    private final CommandRunner commands;
    private final BuildRunner builds;
    private final Limits limits;
    private final String owner;
    private final String prefix;
    private final String network;

    ContainerEnvironment(CommandRunner commands, BuildRunner builds, Limits limits, String owner, String id, boolean internet) {
        this.commands = commands;
        this.builds = builds;
        this.limits = limits;
        this.owner = owner;
        this.prefix = "pp-it-" + owner + "-" + id;
        this.network = prefix;
        close();   // leftovers of an interrupted try
        List<String> create = new ArrayList<>(List.of("docker", "network", "create", "--label", LABEL + "=" + owner));
        if (!internet) create.add("--internal");
        create.add(network);
        must(commands.capture(create, null, SHORT, 10_000), "create the test network");
        pull(limits.image());
        List<String> probe = container(PROBE, Map.of(), true);
        probe.addAll(List.of(limits.image(), "sleep", "infinity"));
        must(commands.capture(probe, null, SHORT, 10_000), "start the probe container");
    }

    /** Why Docker cannot be used, or null when it can. */
    static String unavailable(CommandRunner commands) {
        try {
            var v = commands.capture(List.of("docker", "version", "--format", "{{.Server.Version}}"), null, Duration.ofSeconds(10), 1000);
            return v.ok() ? null : "Docker is not running or not reachable.";
        } catch (IllegalStateException e) {
            return "Docker is not installed on the PatchProof server.";
        }
    }

    /** Removes every container and network this PatchProof instance left behind. */
    static void removeLeftovers(CommandRunner commands, String owner) {
        String filter = "label=" + LABEL + "=" + owner;
        remove(commands, List.of("docker", "ps", "-aq", "--filter", filter), List.of("docker", "rm", "-f", "-v"));
        remove(commands, List.of("docker", "network", "ls", "-q", "--filter", filter), List.of("docker", "network", "rm"));
    }

    private static void remove(CommandRunner commands, List<String> list, List<String> remove) {
        var found = commands.capture(list, null, SHORT, 100_000);
        if (!found.ok() || found.out().isBlank()) return;
        List<String> cmd = new ArrayList<>(remove);
        cmd.addAll(found.out().lines().toList());
        commands.capture(cmd, null, SHORT, 10_000);
    }

    /** Starts a service's jar, which must be at {@code folder}/app.jar. */
    void startJar(String name, Path folder, int port, Map<String, String> env) {
        Map<String, String> all = new java.util.LinkedHashMap<>(Map.of("SERVER_PORT", String.valueOf(port), "PORT", String.valueOf(port)));
        all.putAll(env);
        List<String> cmd = container(name, all, true);
        cmd.addAll(builds.mount(folder, "/app", true));
        cmd.addAll(List.of("-w", "/tmp", limits.image(), "java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"));
        must(commands.capture(cmd, null, SHORT, 10_000), "start " + name);
    }

    void startImage(String name, String image, Map<String, String> env) {
        pull(image);
        List<String> cmd = container(name, env, false);   // images such as postgres drop privileges themselves
        cmd.add(image);
        must(commands.capture(cmd, null, SHORT, 10_000), "start " + name);
    }

    /** Waits until the health path answers 2xx/3xx, or the port accepts connections when there is no path. */
    boolean awaitReady(String name, int port, String healthPath, Duration timeout, Runnable heartbeat) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (healthPath == null ? accepts(name, port) : healthy(name, port, healthPath)) return true;
            if (!running(name)) return false;
            heartbeat.run();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + name, e);
            }
        }
        return false;
    }

    private boolean healthy(String name, int port, String path) {
        Integer status = request("GET", "http://" + name + ":" + port + path, Map.of(), null, Duration.ofSeconds(5)).status();
        return status != null && status >= 200 && status < 400;
    }

    private boolean accepts(String name, int port) {
        return commands.capture(List.of("docker", "exec", prefix + "-" + PROBE, "timeout", "3", "bash", "-c",
                "</dev/tcp/$0/$1", name, String.valueOf(port)), null, Duration.ofSeconds(10), 1000).ok();
    }

    private boolean running(String name) {
        return commands.capture(List.of("docker", "inspect", "-f", "{{.State.Running}}", prefix + "-" + name), null, SHORT, 100)
                .out().strip().equals("true");
    }

    Response request(String method, String url, Map<String, String> headers, String body) {
        return request(method, url, headers, body, limits.requestTimeout());
    }

    /** curl in the probe container. Its options go through stdin, so headers never show in the process list. */
    private Response request(String method, String url, Map<String, String> headers, String body, Duration timeout) {
        var out = commands.capture(List.of("docker", "exec", "-i", prefix + "-" + PROBE, "curl", "-K", "-"),
                curlConfig(method, url, headers, body, timeout), timeout.plusSeconds(15), MAX_BODY);
        String err = out.err();
        int marker = err.lastIndexOf("PP-STATUS:");
        String code = marker < 0 ? "000" : err.substring(marker + 10).strip();
        if (!out.ok() || !code.matches("[1-5]\\d\\d")) {
            String reason = (marker < 0 ? err : err.substring(0, marker)).replaceFirst("(?s).*curl: \\(\\d+\\) ", "").strip();
            return new Response(null, "", reason.isEmpty() ? "no response" : reason);
        }
        return new Response(Integer.parseInt(code), out.out(), null);
    }

    static String curlConfig(String method, String url, Map<String, String> headers, String body, Duration timeout) {
        StringBuilder c = new StringBuilder("silent\nshow-error\ngloboff\n");
        c.append("max-time = ").append(timeout.toSeconds()).append('\n');
        c.append("max-filesize = ").append(MAX_BODY).append('\n');
        c.append("write-out = \"%{stderr}PP-STATUS:%{http_code}\"\n");
        if (method.equals("HEAD")) c.append("head\n");
        else c.append("request = ").append(quoted(method)).append('\n');
        headers.forEach((k, v) -> c.append("header = ").append(quoted(k + ": " + v)).append('\n'));
        if (body != null) {
            if (headers.keySet().stream().noneMatch(h -> h.equalsIgnoreCase("content-type"))) {
                c.append("header = \"Content-Type: application/json\"\n");
            }
            c.append("data-raw = ").append(quoted(body)).append('\n');
        }
        c.append("url = ").append(quoted(url)).append('\n');
        return c.toString();
    }

    private static String quoted(String s) {
        return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + '"';
    }

    /**
     * Runs the operator's test command in a repository's working copy. Besides the test network, this container
     * joins Docker's default network, because Maven needs to download dependencies.
     */
    CommandRunner.Result runSuite(Path workingCopy, List<String> command, Map<String, String> env, String cacheVolume,
                                  String memory, Path log, Duration timeout) {
        String name = prefix + "-suite";
        List<String> create = new ArrayList<>(List.of("docker", "create", "--name", name, "--label", LABEL + "=" + owner,
                "--network", network, "--cpus", limits.cpus(), "--memory", memory, "--pids-limit", "1024",
                "--security-opt", "no-new-privileges", "-v", cacheVolume + ":/root/.m2"));
        env.forEach((k, v) -> create.addAll(List.of("-e", k + "=" + v)));
        create.addAll(builds.mount(workingCopy, "/workspace", false));
        create.addAll(List.of("-w", "/workspace", limits.image()));
        create.addAll(command);
        must(commands.capture(create, null, SHORT, 10_000), "create the test container");
        // Fails harmlessly when the setup's own network already has internet access through another bridge.
        commands.capture(List.of("docker", "network", "connect", "bridge", name), null, SHORT, 10_000);
        return commands.run(List.of("docker", "start", "-a", name), workingCopy, log, timeout, Map.of(),
                () -> commands.capture(List.of("docker", "kill", name), null, SHORT, 1000));
    }

    /** The last lines a container printed. */
    String logs(String name, int lines) {
        var out = commands.capture(List.of("docker", "logs", "--tail", String.valueOf(lines), prefix + "-" + name), null, SHORT, 400_000);
        return (out.out() + out.err()).strip();
    }

    @Override
    public void close() {
        remove(commands, List.of("docker", "ps", "-aq", "--filter", "network=" + network), List.of("docker", "rm", "-f", "-v"));
        remove(commands, List.of("docker", "ps", "-aq", "--filter", "name=^" + prefix + "-"), List.of("docker", "rm", "-f", "-v"));
        commands.capture(List.of("docker", "network", "rm", network), null, SHORT, 1000);
    }

    private List<String> container(String name, Map<String, String> env, boolean dropCapabilities) {
        List<String> cmd = new ArrayList<>(List.of("docker", "run", "-d", "--name", prefix + "-" + name,
                "--label", LABEL + "=" + owner, "--network", network, "--network-alias", name,
                "--cpus", limits.cpus(), "--memory", limits.memory(), "--pids-limit", "512",
                "--security-opt", "no-new-privileges"));
        if (dropCapabilities) cmd.addAll(List.of("--cap-drop", "ALL"));
        env.forEach((k, v) -> cmd.addAll(List.of("-e", k + "=" + v)));
        return cmd;
    }

    private void pull(String image) {
        if (commands.capture(List.of("docker", "image", "inspect", "-f", "ok", image), null, SHORT, 1000).ok()) return;
        must(commands.capture(List.of("docker", "pull", "-q", image), null, limits.pullTimeout(), 10_000), "download the image " + image);
    }

    private static void must(CommandRunner.Output out, String what) {
        if (out.ok()) return;
        String reason = out.err().isBlank() ? out.out() : out.err();
        reason = reason.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("See '")).reduce((a, b) -> b).orElse("unknown error");
        throw new IllegalStateException("Could not " + what + ": " + (reason.length() > 300 ? reason.substring(0, 300) : reason));
    }
}
