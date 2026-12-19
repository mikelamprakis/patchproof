package dev.patchproof.repair;

import dev.patchproof.remediation.RemediationModel;

import static org.assertj.core.api.Assertions.assertThat;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.RepairEdit;
import dev.patchproof.scm.GitWorkspace;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The repair loop against a real git working copy, with a scripted model and a scripted rebuild: the policy and
 * limits are enforced whatever the model asks for, a passing rebuild is committed, and a failing one is discarded.
 */
class BuildRepairerTest {

    static final String SOURCE = "package demo;\n\nimport lib.Old;\n\npublic class Feed {\n    Object make() { return new Old(); }\n}\n";
    static final String TEST = "package demo;\n\nclass FeedTest {\n    void works() { assert true; }\n}\n";

    @TempDir Path tmp;
    Path repo;
    GitWorkspace git;
    String base;
    final List<String> prompts = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        repo = tmp.resolve("repo");
        write("pom.xml", "<project/>\n");
        write("src/main/java/demo/Feed.java", SOURCE);
        write("src/test/java/demo/FeedTest.java", TEST);
        write(".github/workflows/ci.yml", "on: push\n");
        sh("git", "init", "-q", "-b", "main");
        sh("git", "add", "-A");
        sh("git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-q", "-m", "base");
        base = sh("git", "rev-parse", "HEAD").strip();
        write("pom.xml", "<project><!-- upgraded --></project>\n");
        sh("git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-q", "-am", "upgrade");
        git = new GitWorkspace(new CommandRunner(), repo, tmp.resolve("git.log"), null);
    }

    @Test
    void appliesAllowedEditsRefusesTheRestAndCommitsWhenTheRebuildPasses() throws Exception {
        var model = scripted(List.of(List.of(
                turn("Fixing the import.",
                        call("replace_in_file", "pom.xml", "<project>", "<project><!-- hack -->"),
                        call("replace_in_file", ".github/workflows/ci.yml", "on: push", "on: never"),
                        call("replace_in_file", "../outside/A.java", "x", "y"),
                        call("read_file", ".git/config", null, null),
                        call("replace_in_file", "src/main/java/demo/Feed.java", "import lib.Old;", "import lib.New;"),
                        call("replace_in_file", "src/main/java/demo/Feed.java", "new Old()", "new New()")),
                turn("Renamed Old to New."))));
        var builds = rebuilds(passed());

        var result = repairer(model, 3, 60).repair(context(builds));

        assertThat(result.repair().status()).isEqualTo("REPAIRED");
        assertThat(result.build().passed()).isTrue();
        assertThat(result.commit()).isEqualTo(git.head());
        assertThat(result.repair().changedFiles()).containsExactly("src/main/java/demo/Feed.java");
        assertThat(result.repair().needsReview()).isEmpty();
        assertThat(result.repair().diff()).contains("-import lib.Old;", "+import lib.New;");
        List<RepairEdit> edits = result.repair().attempts().getFirst().edits();
        assertThat(edits).extracting(RepairEdit::status).containsExactly("REFUSED", "REFUSED", "REFUSED", "APPLIED", "APPLIED");
        assertThat(edits.get(0).reason()).contains("build files");
        assertThat(edits.get(1).reason()).contains("CI and deployment");
        // The conversation log: what the model wrote, and each call with its result. Reads keep no file content.
        var steps = result.repair().attempts().getFirst().conversation();
        assertThat(steps).extracting(RemediationModel.RepairStep::kind)
                .containsExactly("model", "tool", "tool", "tool", "tool", "tool", "tool", "model");
        assertThat(steps.get(0).text()).isEqualTo("Fixing the import.");
        assertThat(steps.get(1).error()).isTrue();
        assertThat(steps.get(1).text()).startsWith("refused: ");
        assertThat(steps.get(4).tool()).isEqualTo("read_file");
        assertThat(steps.get(4).error()).isTrue();
        var edit = steps.get(5);
        assertThat(edit.path()).isEqualTo("src/main/java/demo/Feed.java");
        assertThat(edit.error()).isFalse();
        assertThat(edit.oldText()).isEqualTo("import lib.Old;");
        assertThat(edit.newText()).isEqualTo("import lib.New;");
        assertThat(steps.getLast().text()).isEqualTo("Renamed Old to New.");
        assertThat(read("pom.xml")).doesNotContain("hack");
        assertThat(read(".github/workflows/ci.yml")).isEqualTo("on: push\n");
        assertThat(read("src/main/java/demo/Feed.java")).contains("new New()");
        assertThat(sh("git", "status", "--porcelain")).isBlank();
        assertThat(sh("git", "log", "-1", "--format=%s")).isEqualTo("Adapt code to the upgraded dependencies\n");

        // The prompt carries the errors, the upgrade diff and the failing file as delimited data.
        assertThat(prompts.getFirst()).contains("<build_errors>", "cannot find symbol", "<upgrade_diff>", "upgraded",
                "<file path=\"src/main/java/demo/Feed.java\">", "import lib.Old;");
    }

    @Test
    void discardsEditsWhenTheBuildStillFailsAfterEveryAttempt() throws Exception {
        var model = scripted(List.of(
                List.of(turn("", call("replace_in_file", "src/main/java/demo/Feed.java", "new Old()", "new Older()")), turn("try 1")),
                List.of(turn("", call("replace_in_file", "src/main/java/demo/Feed.java", "new Older()", "new Oldest()")), turn("try 2"))));
        var builds = rebuilds(failed(), failed());

        var result = repairer(model, 2, 60).repair(context(builds));

        assertThat(result.repair().status()).isEqualTo("FAILED");
        assertThat(result.repair().attempts()).hasSize(2).allSatisfy(a -> assertThat(a.buildStatus()).isEqualTo("FAILED"));
        assertThat(result.repair().note()).contains("still fails after 2 attempt(s)", "discarded");
        assertThat(result.repair().diff()).contains("+    Object make() { return new Oldest(); }");
        assertThat(result.commit()).isNull();
        assertThat(result.build().status()).isEqualTo("FAILED");
        assertThat(read("src/main/java/demo/Feed.java")).isEqualTo(SOURCE);
        assertThat(prompts.get(1)).contains("Attempt 2 of 2", "You said: \"try 1\"");
    }

    @Test
    void testChangesAreKeptButFlaggedForReview() throws Exception {
        var model = scripted(List.of(List.of(
                turn("", call("replace_in_file", "src/main/java/demo/Feed.java", "new Old()", "new New()"),
                        call("replace_in_file", "src/test/java/demo/FeedTest.java", "assert true;", "assert 1 == 1;")),
                turn("Updated the code and the test."))));

        var result = repairer(model, 3, 60).repair(context(rebuilds(passed())));

        assertThat(result.repair().status()).isEqualTo("REPAIRED");
        assertThat(result.repair().needsReview()).containsExactly("src/test/java/demo/FeedTest.java (test code changed)");
    }

    @Test
    void enforcesTheChangedLineBudget() throws Exception {
        String big = "line\n".repeat(10);
        var model = scripted(List.of(List.of(
                turn("", call("replace_in_file", "src/main/java/demo/Feed.java", "new Old()", big)), turn("big"))));

        var result = repairer(model, 3, 5).repair(context(rebuilds()));

        assertThat(result.repair().status()).isEqualTo("NO_EDITS");
        assertThat(result.repair().attempts().getFirst().edits().getFirst().reason()).contains("limited to 5 changed lines");
        assertThat(read("src/main/java/demo/Feed.java")).isEqualTo(SOURCE);
    }

    @Test
    void stopsWhenTheModelGivesUpOrRefuses() throws Exception {
        RepairModel refusing = new RepairModel() {
            public String describe() {
                return "refusing";
            }

            public Conversation start(Request request) {
                return results -> new Turn("", List.of(), "refusal");
            }
        };
        var result = repairer(refusing, 3, 60).repair(context(rebuilds()));
        assertThat(result.repair().status()).isEqualTo("NO_EDITS");
        assertThat(result.repair().note()).contains("declined");
        assertThat(result.repair().attempts()).hasSize(1);
    }

    @Test
    void repairsThroughAnOpenAiCompatibleServer() throws Exception {
        try (var stub = new ChatCompletionsStub()) {
            stub.calls("", new String[] {"read_file", ChatCompletionsStub.args("path", "src/main/java/demo/Feed.java")})
                    .calls("Old was renamed to New.",
                            new String[] {"replace_in_file", ChatCompletionsStub.args("path", "src/main/java/demo/Feed.java",
                                    "old_text", "import lib.Old;", "new_text", "import lib.New;")},
                            new String[] {"replace_in_file", ChatCompletionsStub.args("path", "src/main/java/demo/Feed.java",
                                    "old_text", "new Old()", "new_text", "new New()")})
                    .done("Renamed Old to New.");
            var model = new OpenAiCompatibleRepairModel(stub.baseUrl(), null, "local-model", ChatCompletionsStub.JSON);

            var result = repairer(model, 3, 60).repair(context(rebuilds(passed())));

            assertThat(result.repair().status()).isEqualTo("REPAIRED");
            assertThat(result.repair().provider()).startsWith("local-model (OpenAI-compatible");
            assertThat(result.commit()).isEqualTo(git.head());
            assertThat(read("src/main/java/demo/Feed.java")).contains("import lib.New;", "new New()");
            assertThat(stub.requests).hasSize(3);
            assertThat(stub.requests.get(1).body().get("messages").toString()).contains("public class Feed");
        }
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private BuildRepairer repairer(RepairModel model, int attempts, int lines) {
        return new BuildRepairer(new PatchProofProperties.Repair("recorded", "m", "high", null, attempts,
                Duration.ofMinutes(5), 6, lines, 100_000, null, null), model);
    }

    private BuildRepairer.Context context(Supplier<Build> builds) {
        Change change = new Change("lib:lib", "1.0", "2.0", "VERSION", "pom.xml", "version bumped", List.of(),
                List.of("GHSA-test"), List.of(), List.of(), List.of());
        return new BuildRepairer.Context(repo, repo, git, base, new Plan(List.of(change), List.of()), failed(),
                builds::get, "PatchProof", "pp@example.invalid", () -> {}, "Maven");
    }

    private static Build failed() {
        return new Build("FAILED", "mvn verify", "local", "compile", 10,
                List.of("[ERROR] src/main/java/demo/Feed.java:[6,36] cannot find symbol"), List.of(), null);
    }

    private static Build passed() {
        return new Build("PASSED", "mvn verify", "local", null, 10, List.of(), List.of(), null);
    }

    private static Supplier<Build> rebuilds(Build... results) {
        Deque<Build> queue = new ArrayDeque<>(List.of(results));
        return () -> {
            if (queue.isEmpty()) throw new AssertionError("unexpected rebuild");
            return queue.poll();
        };
    }

    private RepairModel scripted(List<List<RepairModel.Turn>> attempts) {
        return new RepairModel() {
            public String describe() {
                return "scripted";
            }

            public Conversation start(Request request) {
                prompts.add(request.prompt());
                Deque<RepairModel.Turn> turns = new ArrayDeque<>(attempts.get(request.attempt() - 1));
                return results -> turns.isEmpty() ? new Turn("", List.of(), "end_turn") : turns.poll();
            }
        };
    }

    private static RepairModel.Turn turn(String text, RepairModel.ToolCall... calls) {
        return new RepairModel.Turn(text, List.of(calls), calls.length == 0 ? "end_turn" : "tool_use");
    }

    private static int ids;

    private static RepairModel.ToolCall call(String tool, String path, String oldText, String newText) {
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        input.put("path", path);
        if (oldText != null) input.put("old_text", oldText);
        if (newText != null) input.put("new_text", newText);
        return new RepairModel.ToolCall("call_" + (++ids), tool, input);
    }

    private void write(String path, String content) throws IOException {
        Path p = repo.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private String read(String path) throws IOException {
        return Files.readString(repo.resolve(path), StandardCharsets.UTF_8);
    }

    private String sh(String... command) throws Exception {
        Process p = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(1, TimeUnit.MINUTES) || p.exitValue() != 0) throw new IllegalStateException(out);
        return out;
    }
}
