package dev.patchproof.ecosystem;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.ecosystem.UpgradeBatch.Refused;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.BuildRunner.Sandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Runs a package manager in the build sandbox and turns a failure into a short reason. */
final class SandboxTool {

    private static final int MAX_REASON = 600;

    private final BuildRunner builds;
    private final PatchProofProperties props;

    SandboxTool(BuildRunner builds, PatchProofProperties props) {
        this.builds = builds;
        this.props = props;
    }

    void run(Sandbox sandbox, Path project, Path log, List<String> command) throws IOException, Refused {
        int before = Files.exists(log) ? Files.readAllLines(log).size() : 0;
        var result = builds.run(sandbox, project, command, log, props.remediation().resolveTimeout());
        if (result.ok()) return;
        if (result.timedOut()) throw new Refused(command.getFirst() + " timed out after " + props.remediation().resolveTimeout().toMinutes() + " min.");
        List<String> lines = Files.readAllLines(log);
        String reason = String.join(" ", LogExcerpt.of(lines.subList(Math.min(before, lines.size()), lines.size())).stream()
                .limit(8).map(l -> l.replaceAll("[×╰─▶│]", "").replaceFirst("^npm (error|ERR!)", "").strip()).filter(l -> !l.isEmpty()).toList());
        throw new Refused(reason.length() > MAX_REASON ? reason.substring(0, MAX_REASON) + "…" : reason);
    }
}
