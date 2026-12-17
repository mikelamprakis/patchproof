package dev.patchproof.remediation;

import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.ProjectBuild;
import dev.patchproof.remediation.RemediationModel.Verification;
import dev.patchproof.repository.Projects;
import dev.patchproof.repository.Projects.Project;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Puts the results of a repository's projects together, for its one pull request. Only used when there are several. */
final class ProjectResults {

    private ProjectResults() {}

    static Plan plan(Map<Project, Plan> byProject) {
        List<Blocker> blockers = new ArrayList<>();
        byProject.forEach((project, plan) -> plan.blockers().forEach(b -> blockers.add(new Blocker(b.packageName(), b.version(), b.advisories(),
                b.aliases(), in(label(project.dir(), project.ecosystem())) + b.reason(), b.evidence()))));
        return new Plan(byProject.values().stream().flatMap(p -> p.changes().stream()).toList(), blockers,
                byProject.values().stream().filter(p -> p.files() != null).flatMap(p -> p.files().stream()).distinct().toList());
    }

    static Verification verification(Map<Project, Verification> byProject) {
        return new Verification(byProject.values().stream().allMatch(Verification::resolved),
                byProject.values().stream().allMatch(Verification::targetedCleared),
                labelled(byProject, Verification::stillPresent), labelled(byProject, Verification::remainingAdvisories),
                labelled(byProject, Verification::introducedFindings), byProject.values().stream().allMatch(Verification::osvComplete),
                notes(byProject, Verification::note));
    }

    /** Failed as soon as one project fails. The top-level fields describe the first failure. */
    static Build build(List<ProjectBuild> builds) {
        Build failed = builds.stream().map(ProjectBuild::build).filter(b -> !b.passed()).findFirst().orElse(null);
        List<String> errors = new ArrayList<>();
        for (ProjectBuild p : builds) {
            if (p.build().errorExcerpt().isEmpty()) continue;
            errors.add("--- " + label(p.dir(), p.ecosystem()) + " ---");
            errors.addAll(p.build().errorExcerpt());
        }
        List<Artifact> artifacts = builds.stream().flatMap(p -> p.build().artifacts().stream()).toList();
        String notes = builds.stream().filter(p -> p.build().note() != null).map(p -> in(label(p.dir(), p.ecosystem())) + p.build().note())
                .collect(Collectors.joining(" "));
        return new Build(failed == null ? "PASSED" : failed.status(),
                builds.stream().map(p -> label(p.dir(), p.ecosystem()) + ": " + p.build().command()).collect(Collectors.joining("; ")),
                builds.stream().map(p -> p.build().runner()).distinct().collect(Collectors.joining(", ")),
                failed == null ? null : failed.failedStage(), builds.stream().mapToLong(p -> p.build().durationMs()).sum(),
                errors, artifacts, notes.isEmpty() ? null : notes, builds);
    }

    /** "frontend/ (npm)": one folder can hold projects of two ecosystems. */
    static String label(String dir, String ecosystem) {
        return Projects.label(dir) + " (" + ecosystem + ")";
    }

    private static String label(Project p) {
        return label(p.dir(), p.ecosystem());
    }

    private static String in(String label) {
        return "In " + label + ": ";
    }

    private static List<String> labelled(Map<Project, Verification> byProject, Function<Verification, List<String>> values) {
        return byProject.entrySet().stream().flatMap(e -> values.apply(e.getValue()).stream()
                .map(v -> v + " in " + label(e.getKey()))).toList();
    }

    private static <T> String notes(Map<Project, T> byProject, Function<T, String> note) {
        String all = byProject.entrySet().stream().filter(e -> Objects.nonNull(note.apply(e.getValue())))
                .map(e -> in(label(e.getKey())) + note.apply(e.getValue())).collect(Collectors.joining(" "));
        return all.isEmpty() ? null : all;
    }
}
