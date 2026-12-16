package dev.patchproof.inventory;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.scm.GitHubTokenProvider;
import dev.patchproof.scm.GitWorkspace;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Lets PatchProof take the inventory of a repository that was added by hand, from its clone URL. */
@Component
public class ManualInventory {

    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final CommandRunner commands;
    private final GitHubTokenProvider tokens;
    private final PatchProofProperties props;

    public ManualInventory(JdbcClient jdbc, JobQueue jobs, CommandRunner commands, GitHubTokenProvider tokens, PatchProofProperties props) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.commands = commands;
        this.tokens = tokens;
        this.props = props;
    }

    /** Queues an inventory at the default branch's current commit. False when the repository was not added by hand. */
    public boolean request(long repoId) {
        Optional<String[]> row = jdbc.sql("""
                        SELECT full_name, default_branch, clone_url FROM repository
                        WHERE id = :id AND source = 'MANUAL' AND enabled AND removed_at IS NULL""")
                .param("id", repoId).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}).optional();
        if (row.isEmpty()) return false;
        String url = row.get()[2] != null ? row.get()[2] : props.github().webUrl() + "/" + row.get()[0] + ".git";
        String head = GitWorkspace.remoteHead(commands, url, row.get()[1], url.startsWith("https://") ? tokens.tokenFor(row.get()[0]) : null)
                .orElseThrow(() -> new IllegalArgumentException("Could not read branch " + row.get()[1] + " of " + row.get()[0]
                        + ". Check the clone URL, the branch name and the access token."));
        InventoryRefreshJobHandler.request(jobs, jdbc, repoId, head, true);
        return true;
    }
}
