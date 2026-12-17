package dev.patchproof.repository;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The projects inside each repository: found by the inventory, switched on or off by the operator. */
@Component
public class Projects {

    private static final List<String> ORDER = List.of("Maven", "npm", "PyPI");
    /** Vulnerable on purpose or never deployed, most of the time: found, but off until the operator says otherwise. */
    private static final Pattern SAMPLES = Pattern.compile(
            "(?i)(.*/)?(demos?|examples?|samples?|sample-.*|fixtures?|tests?|testdata|test-.*|__tests__|e2e)(/.*)?");
    /** More projects than this are found, but off. */
    static final int MAX_AUTOMATIC = 20;

    /** buildCommand is the effective one: the project's own, or the repository's for its first project. */
    public record Project(String dir, String ecosystem, String buildCommand) {
        public String label() {
            return Projects.label(dir);
        }
    }

    public record Key(String dir, String ecosystem) {}

    public record Change(String dir, String ecosystem, Boolean enabled, String buildCommand) {}

    private final JdbcClient jdbc;

    public Projects(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static String label(String dir) {
        return dir.isEmpty() ? "the root folder" : dir + "/";
    }

    public static boolean isSample(String dir) {
        return SAMPLES.matcher(dir).matches();
    }

    public static Comparator<Key> order() {
        return Comparator.comparingInt((Key k) -> ORDER.indexOf(k.ecosystem()))
                .thenComparingInt(k -> k.dir().isEmpty() ? 0 : k.dir().split("/").length).thenComparing(Key::dir);
    }

    /** The projects PatchProof works on, main project first. */
    public List<Project> covered(long repoId) {
        String repositoryCommand = jdbc.sql("SELECT build_command FROM repository WHERE id = :id").param("id", repoId)
                .query((rs, n) -> Optional.ofNullable(rs.getString(1))).single().filter(c -> !c.isBlank()).orElse(null);
        List<Project> projects = jdbc.sql("""
                        SELECT dir, ecosystem, build_command FROM repository_project
                        WHERE repository_id = :id AND enabled AND present""")
                .param("id", repoId).query((rs, n) -> new Project(rs.getString(1), rs.getString(2), rs.getString(3))).list()
                .stream().sorted(Comparator.comparing(p -> new Key(p.dir(), p.ecosystem()), order())).toList();
        if (projects.isEmpty() || projects.getFirst().buildCommand() != null) return projects;
        List<Project> out = new java.util.ArrayList<>(projects);
        out.set(0, new Project(projects.getFirst().dir(), projects.getFirst().ecosystem(), repositoryCommand));
        return out;
    }

    /** Records what an inventory found. Known projects keep the operator's choice. */
    @Transactional
    public void found(long repoId, List<Key> found) {
        jdbc.sql("UPDATE repository_project SET present = FALSE WHERE repository_id = :id").param("id", repoId).update();
        boolean onlySamples = found.stream().allMatch(k -> isSample(k.dir()));
        int n = 0;
        for (Key k : found.stream().sorted(order()).toList()) {
            boolean on = (onlySamples || !isSample(k.dir())) && n++ < MAX_AUTOMATIC;
            add(repoId, k, on);
        }
    }

    public void add(long repoId, Key k, boolean enabled) {
        jdbc.sql("""
                        INSERT INTO repository_project (repository_id, dir, ecosystem, enabled) VALUES (:id, :dir, :eco, :on)
                        ON CONFLICT (repository_id, dir, ecosystem) DO UPDATE SET present = TRUE""")
                .param("id", repoId).param("dir", k.dir()).param("eco", k.ecosystem()).param("on", enabled).update();
    }

    public void status(long repoId, Key k, String status, String note) {
        jdbc.sql("""
                        UPDATE repository_project SET status = :s, note = :note
                        WHERE repository_id = :id AND dir = :dir AND ecosystem = :eco""")
                .param("s", status).param("note", note).param("id", repoId).param("dir", k.dir()).param("eco", k.ecosystem()).update();
    }

    /** Applies the operator's settings. True when the set of covered projects changed, so a new inventory is needed. */
    @Transactional
    public boolean update(long repoId, List<Change> changes) {
        List<Project> before = covered(repoId);
        for (Change c : changes == null ? List.<Change>of() : changes) {
            int n = jdbc.sql("""
                            UPDATE repository_project SET enabled = COALESCE(:on, enabled), build_command = :command
                            WHERE repository_id = :id AND dir = :dir AND ecosystem = :eco""")
                    .param("on", c.enabled()).param("command", RepositoryService.validBuildCommand(c.buildCommand()))
                    .param("id", repoId).param("dir", c.dir()).param("eco", c.ecosystem()).update();
            if (n == 0) throw new IllegalArgumentException("This repository has no " + c.ecosystem() + " project in " + c.dir());
        }
        List<Project> after = covered(repoId);
        if (after.isEmpty()) throw new IllegalArgumentException("Keep at least one project switched on.");
        return !keys(before).equals(keys(after));
    }

    private static List<Key> keys(List<Project> projects) {
        return projects.stream().map(p -> new Key(p.dir(), p.ecosystem())).toList();
    }
}
