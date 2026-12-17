package dev.patchproof.report;

import static dev.patchproof.report.Markdown.code;
import static dev.patchproof.report.Markdown.text;

import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.report.RunData.FindingRow;
import dev.patchproof.report.RunData.RepoResult;
import dev.patchproof.report.RunData.Run;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/** Writes the consolidated run report and the failure report as Markdown. */
public final class ReportWriter {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
            .withZone(ZoneOffset.UTC);

    private ReportWriter() {}

    public static String outcomeLabel(RepoResult r) {
        if (r.outcome() == null) {
            return r.attemptId() == null ? (r.scanStatus().equals("SKIPPED") ? "skipped" : "detection only") : "in progress";
        }
        return switch (r.outcome()) {
            case "PR_READY" -> "ready PR";
            case "PR_DRAFT" -> "draft PR";
            case "BLOCKED" -> "blocked (no usable fix)";
            case "NO_ACTION" -> "nothing to fix";
            case "SKIPPED" -> "skipped";
            case "FAILED" -> "failed";
            default -> r.outcome().toLowerCase();
        };
    }

    public static boolean hasFailure(RepoResult r) {
        boolean buildFailed = r.build() != null && !r.build().passed();
        boolean verifyFailed = r.verification() != null && !r.verification().passed();
        return buildFailed || verifyFailed || testProblem(r) != null || "FAILED".equals(r.outcome())
                || List.of("FAILED", "INCOMPLETE").contains(r.scanStatus());
    }

    /** The first integration test that failed or could not run, required ones first. */
    static dev.patchproof.integration.IntegrationModel.Result testProblem(RepoResult r) {
        return r.tests().stream().filter(dev.patchproof.integration.IntegrationModel.Result::problem)
                .min(java.util.Comparator.comparing(t -> !t.required())).orElse(null);
    }

    public static String summary(Run run, String failuresUrl) {
        StringBuilder md = new StringBuilder();
        md.append("# PatchProof run #").append(run.id()).append("\n\n");
        md.append("Trigger: ").append(run.trigger().toLowerCase())
                .append(run.requestedBy() == null ? "" : " by " + text(run.requestedBy()))
                .append(" · requested ").append(TIME.format(run.requestedAt())).append("\n\n");
        md.append("> Pull requests contain verified candidate upgrades: dependency trees and builds were checked on ")
                .append("the candidate commit. Nothing was deployed to production.\n\n");
        if (run.repositories().stream().anyMatch(ReportWriter::hasFailure) && failuresUrl != null) {
            md.append("Failures are detailed in the [failure report](").append(failuresUrl).append(").\n\n");
        }

        if (run.newWorkCount() > 0) {
            md.append("## New since the last check\n\n| Repository | Advisory | Package | Version | What changed |\n|---|---|---|---|---|\n");
            for (RepoResult r : run.repositories()) {
                for (RunData.NewWork w : r.newWork()) {
                    md.append("| ").append(text(r.repository())).append(" | [").append(text(w.advisoryId()))
                            .append("](https://osv.dev/vulnerability/").append(w.advisoryId()).append(") | ")
                            .append(code(w.packageName())).append(" | ").append(text(w.version())).append(" | ")
                            .append(switch (w.event()) {
                                case "FIX_ANNOUNCED" -> "fix announced: " + text(String.join(", ", w.fixedVersions()));
                                case "REOPENED" -> "vulnerable again";
                                default -> "new finding";
                            }).append(" |\n");
                }
            }
            md.append("\n");
        }

        md.append("## Overview\n\n| Repository | Commit | Open findings | Remediation | Pull request |\n|---|---|---|---|---|\n");
        for (RepoResult r : run.repositories()) {
            md.append("| ").append(text(r.repository())).append(" | ").append(code(shortSha(r.commit()))).append(" | ")
                    .append(r.findings().size()).append(" | ").append(outcomeLabel(r)).append(" | ")
                    .append(r.prUrl() == null ? "—" : "[#" + r.prNumber() + "](" + r.prUrl() + ")" + (Boolean.TRUE.equals(r.prDraft()) ? " (draft)" : ""))
                    .append(" |\n");
        }

        for (RepoResult r : run.repositories()) {
            md.append("\n## ").append(text(r.repository())).append("\n\n");
            md.append("Commit ").append(code(r.commit())).append(" · detection ").append(r.scanStatus().toLowerCase())
                    .append(" · remediation ").append(outcomeLabel(r)).append("\n\n");
            if (r.scanNote() != null) md.append("Note: ").append(text(r.scanNote())).append("\n\n");

            if (r.findings().isEmpty()) {
                md.append("No open findings.\n");
            } else {
                md.append("| Advisory | Aliases | Severity | Package | Version | Scope | Fixed in | Status |\n|---|---|---|---|---|---|---|---|\n");
                for (FindingRow f : r.findings()) {
                    md.append("| [").append(text(f.advisoryId())).append("](https://osv.dev/vulnerability/")
                            .append(f.advisoryId()).append(") | ").append(text(String.join(", ", f.aliases()))).append(" | ")
                            .append(text(f.severity() == null ? "—" : f.severity().toLowerCase())).append(" | ")
                            .append(code(f.packageName())).append(" | ").append(text(f.version())).append(" | ")
                            .append(text(f.scopes() == null ? "" : f.scopes())).append(" | ")
                            .append(text(f.fixedVersions().isEmpty() ? "none" : String.join(", ", f.fixedVersions())))
                            .append(" | ").append(findingStatus(r, f)).append(" |\n");
                }
            }

            if (r.plan() != null && !r.plan().changes().isEmpty()) {
                md.append("\n**Changes**\n\n");
                for (Change c : r.plan().changes()) {
                    md.append("- ").append(code(c.packageName())).append(" ").append(text(c.fromVersion())).append(" → ")
                            .append(text(c.toVersion())).append(": ").append(text(c.detail())).append(" in ")
                            .append(code(c.file()))
                            .append(c.introducedVia().isEmpty() ? "" : ", transitive via " + code(String.join(", ", c.introducedVia())))
                            .append("\n");
                }
            }
            if (r.plan() != null && !r.plan().blockers().isEmpty()) {
                md.append("\n**Blockers**\n\n");
                for (Blocker b : r.plan().blockers()) {
                    md.append("- ").append(code(b.packageName() + ":" + b.version())).append(" (")
                            .append(text(String.join(", ", b.advisories()))).append("): ").append(text(b.reason()));
                    b.evidence().stream().limit(2).forEach(e -> md.append(" [").append(text(e.label())).append("](")
                            .append(e.url()).append(")"));
                    md.append("\n");
                }
            }
            if (r.verification() != null) {
                var v = r.verification();
                md.append("\n**Verification:** targeted advisories ").append(v.targetedCleared() ? "cleared" : "not cleared")
                        .append("; new advisories introduced: ")
                        .append(v.introducedFindings().isEmpty() ? "none" : text(String.join(", ", v.introducedFindings())))
                        .append(".\n");
            }
            if (r.build() != null && !r.build().perProject().isEmpty()) {
                md.append("\n**Builds:**\n\n").append(dev.patchproof.remediation.PullRequestRenderer.buildTable(r.build()));
                if (!r.build().artifacts().isEmpty()) {
                    md.append("\nArtifacts: ").append(String.join(", ", r.build().artifacts().stream()
                            .map(a -> code(a.path()) + " sha256 " + code(a.sha256().substring(0, 16) + "…")).toList())).append("\n");
                }
            } else if (r.build() != null) {
                md.append("\n**Build:** ").append(r.build().status().toLowerCase())
                        .append(r.build().failedStage() == null ? "" : " at " + code(r.build().failedStage()))
                        .append(" (").append(code(r.build().command())).append(")");
                if (!r.build().artifacts().isEmpty()) {
                    md.append(". Artifacts: ");
                    md.append(String.join(", ", r.build().artifacts().stream()
                            .map(a -> code(a.path()) + " sha256 " + code(a.sha256().substring(0, 16) + "…")).toList()));
                }
                md.append("\n");
            }
            if (r.repair() != null) {
                md.append("\n**Automated repair:** ").append(repairStatus(r.repair())).append(". ")
                        .append(text(r.repair().note())).append("\n");
            }
            if (!r.tests().isEmpty()) {
                md.append("\n### Integration tests\n\n");
                r.tests().forEach(t -> md.append(dev.patchproof.remediation.PullRequestRenderer.testSection(t)));
            }
            if (r.error() != null) md.append("\n**Error:** ").append(text(r.error())).append("\n");
        }
        return md.toString();
    }

    public static Optional<String> failures(Run run, String publicUrl) {
        List<RepoResult> failed = run.repositories().stream().filter(ReportWriter::hasFailure).toList();
        if (failed.isEmpty()) return Optional.empty();
        StringBuilder md = new StringBuilder();
        md.append("# PatchProof run #").append(run.id()).append(": failures\n\n");
        md.append("| Repository | Failure | Stage | Repairs attempted | Pull request |\n|---|---|---|---|---|\n");
        for (RepoResult r : failed) {
            md.append("| ").append(text(r.repository())).append(" | ").append(failureKind(r)).append(" | ")
                    .append(code(failedStage(r))).append(" | ").append(repairsCell(r)).append(" | ")
                    .append(r.prUrl() == null ? "—" : "[#" + r.prNumber() + "](" + r.prUrl() + ")" + (Boolean.TRUE.equals(r.prDraft()) ? " (draft)" : ""))
                    .append(" |\n");
        }
        for (RepoResult r : failed) {
            md.append("\n## ").append(text(r.repository())).append("\n\n");
            md.append("- Failure: ").append(failureKind(r)).append("\n");
            md.append("- Failed stage: ").append(code(failedStage(r))).append("\n");
            if (r.build() != null && !r.build().perProject().isEmpty()) {
                r.build().perProject().stream().filter(p -> !p.build().passed()).forEach(p -> md.append("- Failed project: ")
                        .append(code(p.dir().isEmpty() ? "root folder" : p.dir() + "/")).append(" (").append(text(p.ecosystem())).append(")\n"));
            }
            if (r.build() != null && r.build().note() != null) md.append("- ").append(text(r.build().note())).append("\n");
            if (r.repair() == null || r.repair().attempts().isEmpty()) {
                md.append("- Repairs attempted: none (")
                        .append(r.repair() == null ? r.build() != null && r.build().passed() ? "the build passes; automated repair covers build failures only"
                                : "automated compatibility repair is not enabled for this repository"
                                : text(r.repair().note()))
                        .append(")\n");
            } else {
                md.append("- Repairs attempted: ").append(r.repair().attempts().size()).append(" (")
                        .append(repairStatus(r.repair())).append(")\n");
            }
            if (r.scanNote() != null) md.append("- Detection: ").append(text(r.scanNote())).append("\n");
            if (r.error() != null) md.append("- Error: ").append(text(r.error())).append("\n");
            if (r.verification() != null && !r.verification().introducedFindings().isEmpty()) {
                md.append("- Introduced advisories: ").append(text(String.join(", ", r.verification().introducedFindings()))).append("\n");
            }
            if (r.attemptId() != null) {
                md.append("- Log: [attempt #").append(r.attemptId()).append(" log](").append(publicUrl)
                        .append("/api/attempts/").append(r.attemptId()).append("/log)\n");
            }
            for (var t : r.tests()) {
                if (!t.problem()) continue;
                md.append("\n### Integration test\n\n").append(dev.patchproof.remediation.PullRequestRenderer.testSection(t));
                if (!t.errorExcerpt().isEmpty()) {
                    md.append("```text\n");
                    t.errorExcerpt().forEach(l -> md.append(l.replace("```", "'''")).append("\n"));
                    md.append("```\n");
                }
            }
            if (r.build() != null && !r.build().errorExcerpt().isEmpty()) {
                md.append("\n```text\n");
                r.build().errorExcerpt().forEach(l -> md.append(l.replace("```", "'''")).append("\n"));
                md.append("```\n");
            }
            if (r.repair() != null && !r.repair().attempts().isEmpty()) {
                md.append("\n### Automated repair\n\n")
                        .append(dev.patchproof.remediation.PullRequestRenderer.repairSection(r.repair()));
            }
        }
        return Optional.of(md.toString());
    }

    static String repairStatus(dev.patchproof.remediation.RemediationModel.Repair repair) {
        return switch (repair.status()) {
            case "REPAIRED" -> repair.needsReview().isEmpty() ? "repaired, build passes" : "repaired, needs review";
            case "FAILED" -> "not repaired";
            case "NO_EDITS" -> "no usable edit proposed";
            case "UNAVAILABLE" -> "not available";
            default -> "stopped with an error";
        };
    }

    private static String repairsCell(RepoResult r) {
        if (r.repair() == null || r.repair().attempts().isEmpty()) return "none";
        return r.repair().attempts().size() + ", " + repairStatus(r.repair());
    }

    static String failureKind(RepoResult r) {
        if ("FAILED".equals(r.outcome())) return "remediation error (clone, push or PR publication)";
        if (r.build() != null && !r.build().passed()) {
            return "test".equals(r.build().failedStage()) ? "regression test failure" : "build failure";
        }
        if (r.verification() != null && !r.verification().passed()) return "verification failure";
        if (testProblem(r) != null) {
            var t = testProblem(r);
            return ("FAILED".equals(t.status()) ? "integration test failure" : "integration test could not run")
                    + (t.required() ? "" : " (warning only)");
        }
        return "detection incomplete";
    }

    static String failedStage(RepoResult r) {
        if (r.build() != null && !r.build().passed() && r.build().failedStage() != null) return r.build().failedStage();
        if (r.verification() != null && !r.verification().passed()) return "verify";
        if (testProblem(r) != null && !"FAILED".equals(r.outcome())) {
            var t = testProblem(r);
            return t.setupName() + (t.failedChecks().isEmpty() ? ", " + t.failedStage() : ": " + String.join(", ", t.failedChecks()));
        }
        if ("FAILED".equals(r.outcome())) return r.attemptStatus() == null ? "remediation" : r.attemptStatus().toLowerCase();
        return "detection";
    }

    private static String findingStatus(RepoResult r, FindingRow f) {
        if (r.plan() != null) {
            for (Change c : r.plan().changes()) {
                if (c.packageName().equals(f.packageName()) && c.fromVersion().equals(f.version())
                        && c.advisories().contains(f.advisoryId())) {
                    String pr = r.prNumber() == null ? "" : " in #" + r.prNumber() + (Boolean.TRUE.equals(r.prDraft()) ? " (draft)" : "");
                    return "upgrade to " + text(c.toVersion()) + pr;
                }
            }
            for (Blocker b : r.plan().blockers()) {
                if (b.packageName().equals(f.packageName()) && b.advisories().contains(f.advisoryId())) return "blocked";
            }
        }
        return r.attemptId() == null ? "not attempted" : "open";
    }

    private static String shortSha(String sha) {
        return sha == null ? "—" : sha.substring(0, Math.min(12, sha.length()));
    }
}
