package dev.patchproof.remediation;

import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.Repair;
import dev.patchproof.remediation.RemediationModel.RepairAttempt;
import dev.patchproof.remediation.RemediationModel.RepairEdit;
import dev.patchproof.remediation.RemediationModel.Verification;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Title and Markdown body of a remediation PR. Advisory text is untrusted, so it is escaped. */
public final class PullRequestRenderer {

    private PullRequestRenderer() {}

    public record Input(String repository, long runId, String runUrl, String baseCommit, String patchCommit,
                        Plan plan, Verification verification, Build build, Repair repair, boolean ready,
                        List<FindingInfo> findings) {}

    public static String title(Plan plan) {
        List<String> parts = plan.changes().stream()
                .map(c -> artifact(c.packageName()) + " " + c.toVersion()).distinct().toList();
        String t = "Security: upgrade " + String.join(", ", parts);
        return t.length() > 120 ? "Security: upgrade " + parts.size() + " vulnerable dependencies" : t;
    }

    public static List<String> draftReasons(Verification v, Build b, Repair repair) {
        List<String> reasons = new ArrayList<>();
        if (!v.resolved()) reasons.add("the patched project could not be resolved");
        if (!v.stillPresent().isEmpty()) reasons.add("vulnerable versions are still resolved: " + String.join(", ", v.stillPresent()));
        if (!v.remainingAdvisories().isEmpty()) reasons.add("targeted advisories still match");
        if (!v.introducedFindings().isEmpty()) reasons.add("the upgrade introduces new advisories");
        if (!v.osvComplete()) reasons.add("the candidate could not be fully checked against OSV");
        if (b != null && !b.passed()) {
            reasons.add("the build failed" + (b.failedStage() == null ? "" : " at " + b.failedStage()));
        }
        if (repair != null && repair.repaired() && !repair.needsReview().isEmpty()) {
            reasons.add("the automated repair changed files that need review: " + String.join(", ", repair.needsReview()));
        }
        return reasons;
    }

    public static String body(Input in) {
        Map<String, FindingInfo> byAdvisory = in.findings().stream()
                .collect(Collectors.toMap(FindingInfo::advisoryId, Function.identity(), (a, b) -> a));
        StringBuilder md = new StringBuilder();
        md.append("## PatchProof security upgrades\n\n");
        md.append("> Verified candidate patch for `").append(code(in.repository())).append("`. ")
                .append("Nothing has been deployed; merging follows this repository's review rules.\n\n");
        if (in.ready()) {
            md.append("**Status: ready for review.** The patched dependency tree no longer matches the targeted ")
                    .append("advisories and the build passed")
                    .append(in.repair() != null && in.repair().repaired() ? " after an automated compatibility repair (see Code changes)" : "")
                    .append(".\n\n");
        } else {
            md.append("**Status: draft.** Not ready because ")
                    .append(String.join("; ", draftReasons(in.verification(), in.build(), in.repair()))).append(".\n\n");
        }

        md.append("### Upgrades\n\n| Package | From | To | Advisories | Change |\n|---|---|---|---|---|\n");
        for (Change c : in.plan().changes()) {
            md.append("| `").append(code(c.packageName())).append("` | ").append(cell(c.fromVersion())).append(" | **")
                    .append(cell(c.toVersion())).append("** | ")
                    .append(c.advisories().stream().map(PullRequestRenderer::advisoryLink).collect(Collectors.joining(", ")))
                    .append(" | ").append(cell(c.detail())).append(" in `").append(code(c.file())).append("`")
                    .append(c.introducedVia().isEmpty() ? "" : " (transitive via `" + code(String.join("`, `", c.introducedVia())) + "`)")
                    .append(" |\n");
        }

        md.append("\n### Advisory scope and dependency paths\n\n");
        Set<String> seenPackages = new LinkedHashSet<>();
        for (Change c : in.plan().changes()) {
            if (!seenPackages.add(c.packageName() + c.fromVersion())) continue;
            md.append("**`").append(code(c.packageName())).append(":").append(code(c.fromVersion())).append("`**\n\n");
            for (String id : c.advisories()) {
                FindingInfo f = byAdvisory.get(id);
                md.append("- ").append(advisoryLink(id));
                if (f != null) {
                    if (!f.aliases().isEmpty()) md.append(" (").append(cell(String.join(", ", f.aliases()))).append(")");
                    if (f.severity() != null) md.append(", severity ").append(cell(f.severity().toLowerCase()));
                    if (f.summary() != null) md.append(": ").append(cell(f.summary()));
                    if (!f.fixedVersions().isEmpty()) md.append(". Fixed in ").append(cell(String.join(", ", f.fixedVersions())));
                }
                md.append("\n");
            }
            md.append("\nPaths:\n\n");
            for (List<String> p : c.paths()) {
                md.append("- `").append(code(String.join(" → ", p))).append("`\n");
            }
            md.append("\n");
        }

        if (!in.plan().blockers().isEmpty()) {
            md.append("### Not fixed by this PR\n\n");
            for (Blocker b : in.plan().blockers()) {
                md.append("- `").append(code(b.packageName())).append(":").append(code(b.version())).append("`: ")
                        .append(b.advisories().stream().map(PullRequestRenderer::advisoryLink).collect(Collectors.joining(", ")))
                        .append(". ").append(cell(b.reason())).append("\n");
            }
            md.append("\n");
        }

        Verification v = in.verification();
        md.append("### Verification\n\n");
        md.append("- Base commit `").append(code(in.baseCommit())).append("`, candidate commit `")
                .append(code(in.patchCommit())).append("`\n");
        md.append("- Vulnerable versions removed from the resolved tree: ")
                .append(v.stillPresent().isEmpty() && v.resolved() ? "yes" : "no " + v.stillPresent()).append("\n");
        md.append("- Targeted advisories cleared: ").append(v.targetedCleared() ? "yes" : "no")
                .append(v.remainingAdvisories().isEmpty() ? "" : " (" + cell(String.join(", ", v.remainingAdvisories())) + ")").append("\n");
        md.append("- New advisories introduced: ")
                .append(v.introducedFindings().isEmpty() ? "none" : cell(String.join(", ", v.introducedFindings()))).append("\n");
        if (v.note() != null) md.append("- Note: ").append(cell(v.note())).append("\n");

        Build b = in.build();
        md.append("\n### Build\n\n");
        if (b == null) {
            md.append("Not run.\n");
        } else {
            md.append("- Command: `").append(code(b.command())).append("` (").append(cell(b.runner())).append(")\n");
            md.append("- Result: **").append(b.status().toLowerCase()).append("**")
                    .append(b.failedStage() == null ? "" : " at `" + code(b.failedStage()) + "`")
                    .append(" in ").append(String.format("%.1f", b.durationMs() / 1000.0)).append(" s\n");
            if (!b.errorExcerpt().isEmpty()) {
                md.append("\nBuild errors:\n\n```text\n");
                b.errorExcerpt().forEach(l -> md.append(l.replace("```", "'''")).append("\n"));
                md.append("```\n");
            }
            if (!b.artifacts().isEmpty()) {
                md.append("\nArtifacts built from the candidate commit:\n\n");
                b.artifacts().forEach(a -> md.append("- `").append(code(a.path())).append("` sha256 `")
                        .append(a.sha256()).append("`\n"));
            }
        }

        md.append("\n### Code changes\n\n");
        String versionFiles = in.plan().changes().stream().map(Change::file).distinct().map(f -> "`" + code(f) + "`")
                .collect(Collectors.joining(", "));
        Repair r = in.repair();
        if (r == null || "UNAVAILABLE".equals(r.status())) {
            md.append("Only dependency versions were changed (").append(versionFiles)
                    .append("). No source files were edited and no automated repair was attempted.\n");
            if (r != null) md.append(cell(r.note())).append("\n");
            if (b != null && !b.passed()) md.append("The upgrade needs code changes to build; see the build errors above.\n");
        } else {
            md.append("Dependency versions were changed in ").append(versionFiles).append(".\n\n");
            md.append(repairSection(r));
        }

        md.append("\n### Evidence\n\n");
        Set<String> urls = new LinkedHashSet<>();
        for (Change c : in.plan().changes()) {
            for (Evidence e : c.evidence()) {
                if (urls.add(e.url())) md.append("- [").append(cell(e.label())).append("](").append(e.url().replace(")", "%29")).append(")\n");
            }
        }
        md.append("\n---\nGenerated by PatchProof for [run #").append(in.runId()).append("](").append(in.runUrl()).append(").\n");
        return md.toString();
    }

    /**
     * The automated repair: what it changed (as a diff) or why it gave up, and every attempt with its edits and the
     * rerun build. Shared by the PR body and the reports.
     */
    public static String repairSection(Repair r) {
        StringBuilder md = new StringBuilder();
        md.append(r.repaired() ? "**Automated compatibility repair: the build passes.** "
                : "**Automated compatibility repair: not successful.** ");
        md.append(cell(r.note())).append(" Proposed by ").append(cell(r.provider()))
                .append("; PatchProof applied the edits within its file and size limits and reran the original build.\n\n");
        if (r.repaired() && r.originalErrors() != null && !r.originalErrors().isEmpty()) {
            md.append("The upgrade first broke the build").append(r.originalStage() == null ? "" : " at `" + code(r.originalStage()) + "`")
                    .append(":\n\n```text\n");
            r.originalErrors().forEach(l -> md.append(l.replace("```", "'''")).append("\n"));
            md.append("```\n\n");
        }
        if (r.repaired()) {
            md.append("Repair commit `").append(code(r.commit())).append("` changed ")
                    .append(r.changedFiles().stream().map(f -> "`" + code(f) + "`").collect(Collectors.joining(", "))).append(".\n\n");
            if (!r.needsReview().isEmpty()) {
                md.append("Needs review: ").append(cell(String.join(", ", r.needsReview()))).append(".\n\n");
            }
        }
        if (r.diff() != null && !r.diff().isBlank()) {
            md.append(r.repaired() ? "Repair diff:" : "Discarded repair diff:").append("\n\n```diff\n")
                    .append(r.diff().replace("```", "'''")).append("\n```\n\n");
        }
        md.append("| Attempt | Edits | Rebuild | Model's explanation |\n|---|---|---|---|\n");
        for (RepairAttempt a : r.attempts()) {
            String edits = a.edits().isEmpty() ? "none" : a.edits().stream().map(PullRequestRenderer::edit)
                    .collect(Collectors.joining("<br>"));
            String rebuild = a.buildStatus() == null ? "not run" : a.buildStatus().toLowerCase()
                    + (a.failedStage() == null ? "" : " at " + a.failedStage());
            md.append("| ").append(a.number()).append(" | ").append(edits).append(" | ").append(cell(rebuild))
                    .append(" | ").append(cell(a.summary())).append(" |\n");
        }
        return md.toString();
    }

    private static String edit(RepairEdit e) {
        String what = "`" + code(e.file()) + "` " + e.status().toLowerCase();
        if (e.linesChanged() > 0) what += " (" + e.linesChanged() + " lines)";
        if (e.reason() != null) what += ": " + cell(e.reason());
        return what;
    }

    private static String advisoryLink(String id) {
        return "[" + cell(id) + "](https://osv.dev/vulnerability/" + id.replaceAll("[^A-Za-z0-9-]", "") + ")";
    }

    private static String artifact(String packageName) {
        int i = packageName.indexOf(':');
        return i < 0 ? packageName : packageName.substring(i + 1);
    }

    /** Text placed in a table cell or sentence: no pipes, newlines or HTML. */
    static String cell(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Text placed inside inline code. */
    static String code(String s) {
        return s == null ? "" : s.replace("`", "'").replace("\n", " ");
    }
}
