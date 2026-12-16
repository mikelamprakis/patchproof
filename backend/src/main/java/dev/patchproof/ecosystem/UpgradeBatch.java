package dev.patchproof.ecosystem;

import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.remediation.RemediationPlanner.Target;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Applies upgrades with a tool that resolves the whole project and may say no. All together first; when that fails,
 * one by one, so that a single impossible upgrade is reported as a blocker and the rest still happen.
 */
final class UpgradeBatch {

    /** The tool refused. The message is shown to the operator. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    interface Upgrade {
        /** Changes the project's files, starting from their current content. */
        List<Change> apply(List<Target> targets) throws IOException, Refused;
    }

    private UpgradeBatch() {}

    static Plan run(Path workingCopy, Path project, Decision decision, Set<String> files, Runnable heartbeat, Upgrade upgrade)
            throws IOException {
        Map<String, String> original = ProjectFiles.save(project, files);
        List<Change> changes = new ArrayList<>();
        List<Blocker> blockers = new ArrayList<>(decision.blockers());
        boolean together = decision.targets().size() > 1;
        if (together) {
            try {
                changes.addAll(upgrade.apply(decision.targets()));
            } catch (Refused e) {
                ProjectFiles.restore(project, original);
                together = false;
            }
            heartbeat.run();
        }
        if (!together) {
            for (Target t : decision.targets()) {
                Map<String, String> before = ProjectFiles.save(project, files);
                try {
                    changes.addAll(upgrade.apply(List.of(t)));
                } catch (Refused e) {
                    ProjectFiles.restore(project, before);
                    blockers.add(new Blocker(t.packageName(), t.fromVersion(), RemediationPlanner.ids(t.findings()),
                            RemediationPlanner.aliases(t.findings()), "Version " + t.toVersion() + " could not be applied: "
                            + e.getMessage(), t.evidence()));
                }
                heartbeat.run();
            }
        }
        Set<String> changed = new LinkedHashSet<>();
        for (var e : ProjectFiles.save(project, files).entrySet()) {
            if (!Objects.equals(e.getValue(), original.get(e.getKey()))) {
                changed.add(workingCopy.relativize(project.resolve(e.getKey())).toString());
            }
        }
        return new Plan(changes, blockers, List.copyOf(changed));
    }
}
