package dev.patchproof.report;

import static dev.patchproof.report.Markdown.text;

import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.report.RunData.RepoResult;
import dev.patchproof.report.RunData.Run;
import java.util.List;

/**
 * The operator summary. It links to the reports and PRs and names failures by stage only: no build logs, error
 * output or credentials ever go into email.
 */
public final class SummaryEmail {

    public record Rendered(String subject, String text, String html) {}

    private SummaryEmail() {}

    public static Rendered render(Run run, String runUrl, String summaryUrl, String failuresUrl) {
        List<RepoResult> ready = run.repositories().stream().filter(r -> "PR_READY".equals(r.outcome())).toList();
        List<RepoResult> draft = run.repositories().stream().filter(r -> "PR_DRAFT".equals(r.outcome())).toList();
        List<RepoResult> blocked = run.repositories().stream()
                .filter(r -> r.plan() != null && !r.plan().blockers().isEmpty()).toList();
        List<RepoResult> failed = run.repositories().stream().filter(ReportWriter::hasFailure).toList();

        int news = run.newWorkCount();
        boolean remediated = run.repositories().stream().anyMatch(r -> r.attemptId() != null);
        String subject = "PatchProof run #" + run.id() + ": "
                + (remediated ? ready.size() + " ready, " + draft.size() + " draft"
                        : news + " new finding" + (news == 1 ? "" : "s"))
                + (blocked.isEmpty() ? "" : ", " + blocked.size() + " blocked")
                + (failed.isEmpty() ? "" : ", " + failed.size() + " with failures");

        StringBuilder md = new StringBuilder();
        md.append("PatchProof finished run #").append(run.id()).append(" (").append(run.trigger().toLowerCase())
                .append(") across ").append(run.repositories().size()).append(" repositories.\n\n");
        md.append("These are **verified candidate upgrades**, checked on the candidate commit. ")
                .append("Nothing has been merged or deployed to production.\n\n");
        md.append("- [Run report](").append(summaryUrl).append(")\n");
        if (failuresUrl != null) md.append("- [Failure report](").append(failuresUrl).append(")\n");
        md.append("- [Run in the dashboard](").append(runUrl).append(")\n");

        if (news > 0) {
            md.append("\n**New since the last check**\n\n");
            for (RepoResult r : run.repositories()) {
                for (RunData.NewWork w : r.newWork()) {
                    md.append("- ").append(text(r.repository())).append(": ").append(text(w.packageName()))
                            .append(" ").append(text(w.version())).append(", ").append(text(w.advisoryId()))
                            .append(" (").append(switch (w.event()) {
                                case "FIX_ANNOUNCED" -> "a fix is now available: " + text(String.join(", ", w.fixedVersions()));
                                case "REOPENED" -> "vulnerable again";
                                default -> w.fixedVersions().isEmpty() ? "new, no fix yet"
                                        : "new, fixed in " + text(String.join(", ", w.fixedVersions()));
                            }).append(")\n");
                }
            }
        }

        section(md, "Ready for review", ready);
        section(md, "Draft (unresolved failures)", draft);
        if (!blocked.isEmpty()) {
            md.append("\n**Blocked: no usable fix**\n\n");
            for (RepoResult r : blocked) {
                for (Blocker b : r.plan().blockers()) {
                    md.append("- ").append(text(r.repository())).append(": ").append(text(b.packageName()))
                            .append(" ").append(text(b.version())).append(" (")
                            .append(text(String.join(", ", b.advisories()))).append(")\n");
                }
            }
        }
        if (!failed.isEmpty()) {
            md.append("\n**Failures**\n\n");
            for (RepoResult r : failed) {
                md.append("- ").append(text(r.repository())).append(": ").append(ReportWriter.failureKind(r))
                        .append(" at ").append(text(ReportWriter.failedStage(r))).append("\n");
            }
            md.append("\nDetails and logs are in the failure report (sign-in required).\n");
        }
        if (ready.isEmpty() && draft.isEmpty()) {
            md.append(remediated ? "\nNo pull requests were opened in this run.\n"
                    : "\nThis run checked for vulnerabilities only; it did not prepare pull requests.\n");
        }

        String markdown = md.toString();
        String html = "<!doctype html><html><body style=\"font-family:-apple-system,Segoe UI,sans-serif;"
                + "color:#0f172a;max-width:640px\">" + Markdown.toHtml(markdown) + "</body></html>";
        return new Rendered(subject, plain(markdown), html);
    }

    private static void section(StringBuilder md, String title, List<RepoResult> repos) {
        if (repos.isEmpty()) return;
        md.append("\n**").append(title).append("**\n\n");
        for (RepoResult r : repos) {
            md.append("- ").append(text(r.repository())).append(": [PR #").append(r.prNumber()).append("](")
                    .append(r.prUrl()).append(")");
            if (r.plan() != null && !r.plan().changes().isEmpty()) {
                md.append(", ").append(text(String.join(", ", r.plan().changes().stream()
                        .map(c -> c.packageName() + " " + c.fromVersion() + " → " + c.toVersion()).distinct().toList())));
            }
            md.append("\n");
        }
    }

    /** Markdown to readable plain text: links become "label (url)". */
    private static String plain(String markdown) {
        return markdown.replaceAll("\\[([^\\]]+)]\\(([^)]+)\\)", "$1 ($2)").replace("**", "").replace("\\", "");
    }
}
