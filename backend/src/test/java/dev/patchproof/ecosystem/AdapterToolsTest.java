package dev.patchproof.ecosystem;

import static org.assertj.core.api.Assertions.assertThat;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.remediation.RemediationPlanner.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The upgrade strategies with the real npm, uv and Poetry against the real registries. Skipped where a tool is missing.
 * -Dpatchproof.test.runner=docker runs them in the sandbox images, whose tool versions can behave differently.
 */
class AdapterToolsTest {

    @TempDir Path dir;
    Path log;
    BuildRunner runner;
    EcosystemAdapter npm;
    EcosystemAdapter python;

    @BeforeEach
    void setUp() throws Exception {
        log = Files.createTempFile("pp-adapter", ".log");
        var props = new PatchProofProperties("http://localhost", "/work", "/data", null, null, null,
                new PatchProofProperties.Remediation("b", "mvn verify", Duration.ofMinutes(5), Duration.ofMinutes(5), "n", "e"),
                new PatchProofProperties.Runner(System.getProperty("patchproof.test.runner", "local"), "m", "m", "2", "3g", null,
                        "node:22-bookworm-slim", "patchproof-npm-cache", "ghcr.io/astral-sh/uv:python3.13-bookworm-slim", "patchproof-python-cache"), null, null, null, null, null, null, null);
        runner = new BuildRunner(new CommandRunner(), props);
        npm = new NpmAdapter(runner, null, props);
        python = new PythonAdapter(runner, null, props);
    }

    private static void requires(String tool) {
        try {
            Process p = new ProcessBuilder(tool, "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            Assumptions.assumeTrue(p.waitFor() == 0);
        } catch (Exception e) {
            Assumptions.abort(tool + " is not on PATH");
        }
    }

    private void file(String name, String content) throws Exception {
        Files.createDirectories(dir.resolve(name).getParent());
        Files.writeString(dir.resolve(name), content);
    }

    private void tool(String... command) {
        assertThat(new CommandRunner().run(List.of(command), dir, log, Duration.ofMinutes(5)).ok()).as(String.join(" ", command)).isTrue();
    }

    /** Targets a package that the project's own inventory contains, with that inventory's paths. */
    private Plan upgrade(EcosystemAdapter adapter, String... nameFromTo) throws Exception {
        var modules = adapter.inventory(dir, log).modules();
        List<Target> targets = new java.util.ArrayList<>();
        for (int i = 0; i < nameFromTo.length; i += 3) {
            String name = nameFromTo[i];
            String from = nameFromTo[i + 1];
            var paths = modules.stream().flatMap(m -> m.packages().stream()).filter(p -> p.name().equals(name) && p.version().equals(from))
                    .map(p -> p.path()).toList();
            assertThat(paths).as(name + " " + from + " in the inventory").isNotEmpty();
            targets.add(new Target(name, from, nameFromTo[i + 2], List.of(new FindingInfo(1, "GHSA-test", List.of(), "HIGH", "x", adapter.ecosystem(), name,
                    from, List.of(nameFromTo[i + 2]), paths, List.of("prod"), List.of())), List.of()));
        }
        return adapter.apply(dir, dir, new Decision(targets, List.of()), log, () -> {});
    }

    private List<String> versions(EcosystemAdapter adapter, String name) throws Exception {
        return adapter.inventory(dir, log).modules().stream().flatMap(m -> m.packages().stream()).filter(p -> p.name().equals(name))
                .map(p -> p.version()).distinct().toList();
    }

    @Test
    void npmEditsTheManifestOrOverridesOrOnlyTheLockfile() throws Exception {
        requires("npm");
        file("package.json", """
                {
                  "name": "t",
                  "version": "1.0.0",
                  "dependencies": {"lodash": "^4.17.20", "mkdirp": "0.5.1", "debug": "4.3.4"},
                  "overrides": {"lodash": "4.17.20", "ms": "2.1.1"}
                }
                """);
        // Lock old versions first, then drop the overrides that held them there.
        file("package.json", Files.readString(dir.resolve("package.json")).replace("\"lodash\": \"^4.17.20\", \"mkdirp\"", "\"lodash\": \"4.17.20\", \"mkdirp\"")
                .replace("\"ms\": \"2.1.1\"", "\"ms\": \"2.1.2\""));
        tool("npm", "install", "--package-lock-only", "--ignore-scripts", "--no-audit", "--no-fund");
        file("package.json", """
                {
                  "name": "t",
                  "version": "1.0.0",
                  "dependencies": {"lodash": "^4.17.20", "mkdirp": "0.5.1", "debug": "^4.3.4"}
                }
                """);
        Plan plan = upgrade(npm, "lodash", "4.17.20", "4.18.0", "minimist", "0.0.8", "0.2.4");
        assertThat(plan.blockers()).isEmpty();
        assertThat(plan.changes()).extracting(c -> c.packageName() + " " + c.strategy()).containsExactly("lodash MANIFEST", "minimist OVERRIDE");
        assertThat(plan.changes().get(1).introducedVia()).containsExactly("mkdirp");
        assertThat(plan.files()).containsExactly("package.json", "package-lock.json");
        assertThat(Files.readString(dir.resolve("package.json"))).isEqualTo("""
                {
                  "name": "t",
                  "version": "1.0.0",
                  "dependencies": {"lodash": "^4.18.0", "mkdirp": "0.5.1", "debug": "^4.3.4"},
                  "overrides": {
                    "mkdirp": {
                      "minimist": "0.2.4"
                    }
                  }
                }
                """);
        assertThat(versions(npm, "minimist")).containsExactly("0.2.4");
        assertThat(versions(npm, "lodash")).containsExactly("4.18.0");   // the chosen version, although ^ allows 4.18.1
        assertThat(versions(npm, "ms")).containsExactly("2.1.2");   // nothing else moved
        installs();
    }

    @Test
    void npmLeavesTheManifestAloneWhenParentsAcceptTheNewVersion() throws Exception {
        requires("npm");
        String manifest = "{\n  \"name\": \"t\",\n  \"version\": \"1.0.0\",\n  \"dependencies\": {\n    \"mkdirp\": \"0.5.6\"\n  }\n}\n";
        file("package.json", manifest.replace("  }\n}", "  },\n  \"overrides\": {\n    \"minimist\": \"1.2.6\"\n  }\n}"));
        tool("npm", "install", "--package-lock-only", "--ignore-scripts", "--no-audit", "--no-fund");
        file("package.json", manifest);
        Plan plan = upgrade(npm, "minimist", "1.2.6", "1.2.7");
        assertThat(plan.changes()).singleElement().satisfies(c -> assertThat(c.strategy()).isEqualTo("LOCKFILE"));
        assertThat(plan.files()).containsExactly("package-lock.json");
        assertThat(Files.readString(dir.resolve("package.json"))).isEqualTo(manifest);
        assertThat(versions(npm, "minimist")).containsExactly("1.2.7");
        installs();
    }

    /** npm ci refuses a lockfile that does not match package.json. */
    private void installs() throws Exception {
        var step = npm.build(dir, null).steps().getFirst();
        assertThat(runner.run(npm.sandbox(), dir, step.command(), log, Duration.ofMinutes(5)).ok()).as(Files.readString(log)).isTrue();
    }

    @Test
    void anImpossibleUpgradeBecomesABlockerAndTheOthersStillHappen() throws Exception {
        requires("uv");
        file("requirements.txt", "jinja2==3.1.2\nrequests==2.31.0\nurllib3==2.0.6  # keep\n");
        // requests 2.31.0 only accepts urllib3 below 3, and idna below 4.
        Plan plan = upgrade(python, "jinja2", "3.1.2", "3.1.6", "urllib3", "2.0.6", "99.0");
        assertThat(plan.changes()).singleElement().satisfies(c -> assertThat(c.packageName()).isEqualTo("jinja2"));
        assertThat(plan.blockers()).singleElement().satisfies(b -> assertThat(b.reason()).contains("Version 99.0 could not be applied", "urllib3"));
        assertThat(Files.readString(dir.resolve("requirements.txt"))).isEqualTo("jinja2==3.1.6\nrequests==2.31.0\nurllib3==2.0.6  # keep\n");
    }

    @Test
    void requirementsGetAPinForATransitivePackageAndCompiledFilesAreRegenerated() throws Exception {
        requires("uv");
        file("requirements.in", "requests==2.31.0\nidna==3.6\n");
        tool("uv", "pip", "compile", "requirements.in", "-o", "requirements.txt", "--generate-hashes");
        file("requirements.in", "requests==2.31.0\n");
        Plan plan = upgrade(python, "idna", "3.6", "3.15");
        assertThat(plan.blockers()).isEmpty();
        assertThat(Files.readString(dir.resolve("requirements.txt"))).contains("idna==3.15", "--hash=sha256:").doesNotContain("idna==3.6");
        assertThat(plan.files()).containsExactly("requirements.txt");

        Files.delete(dir.resolve("requirements.in"));
        file("requirements.txt", "jinja2==3.1.6\n");
        String markup = versions(python, "markupsafe").getFirst();
        plan = upgrade(python, "markupsafe", markup, "3.0.1");
        assertThat(plan.changes()).singleElement().satisfies(c -> {
            assertThat(c.strategy()).isEqualTo("PIN");
            assertThat(c.introducedVia()).containsExactly("jinja2");
        });
        assertThat(Files.readString(dir.resolve("requirements.txt"))).isEqualTo("jinja2==3.1.6\nmarkupsafe==3.0.1  # PatchProof: transitive, GHSA-test\n");
    }

    @Test
    void uvAndPoetryProjects() throws Exception {
        requires("uv");
        String project = """
                [project]
                name = "t"
                version = "0.1.0"
                requires-python = ">=3.12"
                dependencies = ["jinja2==3.1.2", "requests>=2.31"%s]
                """;
        file("pyproject.toml", project.formatted(""));
        tool("uv", "lock", "--upgrade-package", "idna==3.6");
        assertThat(python.inventory(dir, log).modules()).singleElement().satisfies(m -> assertThat(m.coordinates()).isEqualTo("t@0.1.0"));
        Plan plan = upgrade(python, "jinja2", "3.1.2", "3.1.6", "idna", "3.6", "3.15");
        assertThat(plan.changes()).extracting(c -> c.packageName() + " " + c.toVersion() + " " + c.strategy())
                .containsExactly("jinja2 3.1.6 MANIFEST", "idna 3.15 LOCKFILE");
        assertThat(plan.files()).containsExactly("pyproject.toml", "uv.lock");

        Files.delete(dir.resolve("uv.lock"));
        file("pyproject.toml", project.formatted(", \"idna==3.6\"") + "[tool.poetry]\npackage-mode = false\n");
        tool("uvx", "--from", PythonAdapter.POETRY, "poetry", "lock", "--no-interaction");
        plan = upgrade(python, "jinja2", "3.1.2", "3.1.6", "idna", "3.6", "3.15");
        assertThat(plan.blockers()).isEmpty();
        assertThat(plan.files()).containsExactly("pyproject.toml", "poetry.lock");
        assertThat(versions(python, "jinja2")).containsExactly("3.1.6");
        assertThat(versions(python, "idna")).containsExactly("3.15");
    }
}
