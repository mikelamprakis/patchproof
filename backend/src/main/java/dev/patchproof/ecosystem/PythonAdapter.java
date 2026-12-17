package dev.patchproof.ecosystem;

import dev.patchproof.advisory.VersionScheme;
import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.ecosystem.UpgradeBatch.Refused;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.BuildRunner.Sandbox;
import dev.patchproof.inventory.ParsedModule;
import dev.patchproof.remediation.BuiltArtifacts;
import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.remediation.RemediationPlanner.Target;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Python projects locked by uv or Poetry, or described by requirements files. uv does the resolving and installing
 * for all of them (it can also run Poetry); it runs in the sandbox because building a Python package runs its code.
 */
@Component
public class PythonAdapter implements EcosystemAdapter {

    private enum Kind { UV, POETRY, REQUIREMENTS }

    static final String POETRY = "poetry==2.1.4";
    private static final String PYPROJECT = "pyproject.toml";
    private static final Pattern REQUIREMENTS_FILE = Pattern.compile("[\\w.-]*requirements[\\w.-]*\\.txt");
    private static final Pattern SKIPPED = Pattern.compile("(^|.*/)(\\.venv|venv|node_modules|\\.git|build|dist|\\.tox)(/.*)?");

    private final BuildRunner builds;
    private final PackageRegistries registries;
    private final PatchProofProperties props;

    public PythonAdapter(BuildRunner builds, PackageRegistries registries, PatchProofProperties props) {
        this.builds = builds;
        this.registries = registries;
        this.props = props;
    }

    @Override
    public String ecosystem() {
        return "PyPI";
    }

    @Override
    public String describe() {
        return "Python (uv.lock, poetry.lock or requirements.txt)";
    }

    @Override
    public boolean isProject(Path dir) {
        return kind(dir) != null;
    }

    @Override
    public boolean standsAlone(Path dir) {
        return kind(dir) == Kind.UV || kind(dir) == Kind.POETRY;
    }

    @Override
    public String missing(Path dir) {
        if (isProject(dir)) return null;
        if (ProjectFiles.exists(dir, "Pipfile")) {
            return "This is a Pipenv project. PatchProof supports uv.lock, poetry.lock and requirements.txt.";
        }
        if (ProjectFiles.exists(dir, PYPROJECT) && PythonLocks.requirements(readToml(dir)).stream().anyMatch(r -> PythonRequirement.name(r) != null)) {
            return "pyproject.toml has no lockfile next to it. Commit uv.lock or poetry.lock so the installed versions are known.";
        }
        return null;
    }

    private static Kind kind(Path dir) {
        if (ProjectFiles.exists(dir, PYPROJECT) && ProjectFiles.exists(dir, "uv.lock")) return Kind.UV;
        if (ProjectFiles.exists(dir, PYPROJECT) && ProjectFiles.exists(dir, "poetry.lock")) return Kind.POETRY;
        return requirementFiles(dir).isEmpty() ? null : Kind.REQUIREMENTS;
    }

    private static JsonNode readToml(Path dir) {
        try {
            return PythonLocks.toml(ProjectFiles.read(dir, PYPROJECT));
        } catch (IOException | RuntimeException e) {
            return PythonLocks.toml("");
        }
    }

    /** requirements*.txt and requirements/*.txt, the main file first. */
    private static List<String> requirementFiles(Path dir) {
        List<String> out = new ArrayList<>();
        for (String sub : List.of("", "requirements")) {
            Path folder = dir.resolve(sub);
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue;
            try (Stream<Path> files = Files.list(folder)) {
                files.map(p -> p.getFileName().toString())
                        .filter(n -> sub.isEmpty() ? REQUIREMENTS_FILE.matcher(n).matches() : n.matches("[\\w.-]+\\.txt"))
                        .filter(n -> !n.contains("constraint") && !n.startsWith("."))
                        .map(n -> sub.isEmpty() ? n : sub + "/" + n).filter(n -> ProjectFiles.exists(dir, n)).forEach(out::add);
            } catch (IOException e) {
                return List.of();
            }
        }
        out.sort(Comparator.comparing((String f) -> !f.equals("requirements.txt")).thenComparing(PythonLocks::devFile).thenComparing(f -> f));
        return out;
    }

    // --- inventory -----------------------------------------------------------------------------------------------

    @Override
    public Inventory inventory(Path project, Path log) throws IOException {
        try {
            return switch (kind(project)) {
                case UV -> new Inventory(true, null, PythonLocks.uv(ProjectFiles.read(project, "uv.lock")));
                case POETRY -> new Inventory(true, null, PythonLocks.poetry(ProjectFiles.read(project, "poetry.lock"), readToml(project)));
                case REQUIREMENTS -> {
                    List<ParsedModule> modules = new ArrayList<>();
                    boolean open = false;
                    for (String file : requirementFiles(project)) {
                        ParsedModule m = resolve(project, file, log);
                        modules.add(m);
                        Set<String> pinned = new LinkedHashSet<>();
                        for (String l : ProjectFiles.read(project, file).split("\\R")) {
                            String r = requirement(l);
                            if (PythonRequirement.pinned(r)) pinned.add(PythonRequirement.name(r));
                        }
                        open |= !includes(project, file) && m.packages().stream().anyMatch(p -> !pinned.contains(p.name()));
                    }
                    yield new Inventory(true, open ? "Not every version is pinned in the requirements files; the others are what a fresh "
                            + "installation gets today, which can differ from what is deployed." : null, modules);
                }
            };
        } catch (Refused e) {
            return Inventory.failed("uv could not resolve the requirements: " + e.getMessage());
        }
    }

    private ParsedModule resolve(Path project, String file, Path log) throws IOException, Refused {
        if (source(project, file) != null) return PythonLocks.requirements(file, ProjectFiles.read(project, file));
        String out = ".patchproof-resolved.txt";
        Files.deleteIfExists(project.resolve(out));
        try {
            run(project, log, List.of("uv", "pip", "compile", file, "--strip-extras", "--no-header", "--annotation-style", "split", "-o", out));
            return PythonLocks.requirements(file, ProjectFiles.read(project, out));
        } finally {
            Files.deleteIfExists(project.resolve(out));
        }
    }

    /** The .in file a compiled requirements file was made from, or null. */
    private static String source(Path project, String file) {
        String in = file.substring(0, file.length() - ".txt".length()) + ".in";
        return ProjectFiles.exists(project, in) ? in : null;
    }

    private static boolean includes(Path project, String file) throws IOException {
        return ProjectFiles.read(project, file).lines().anyMatch(l -> l.matches("\\s*(-r|--requirement)\\b.*"));
    }

    /** A requirements line without its comment. */
    private static String requirement(String line) {
        return line.replaceFirst("(^|\\s+)#.*$", "");
    }

    private void run(Path project, Path log, List<String> command) throws IOException, Refused {
        new SandboxTool(builds, props).run(sandbox(), project, log, command);
    }

    @Override
    public List<String> publishedVersions(String packageName) {
        return registries.pypiVersions(packageName);
    }

    @Override
    public Evidence registryEvidence(String packageName) {
        return new Evidence("Registry metadata", registries.pypiUrl(packageName));
    }

    @Override
    public Evidence releaseEvidence(String packageName, String version) {
        return new Evidence("Release " + version + " on PyPI", "https://pypi.org/project/" + packageName + "/" + version + "/");
    }

    // --- upgrades ------------------------------------------------------------------------------------------------

    @Override
    public Plan apply(Path workingCopy, Path project, Decision decision, Path log, Runnable heartbeat) throws IOException {
        Kind kind = kind(project);
        Set<String> files = new LinkedHashSet<>();
        if (kind == Kind.REQUIREMENTS) {
            for (String f : requirementFiles(project)) {
                files.add(f);
                if (source(project, f) != null) files.add(source(project, f));
            }
        } else {
            files.addAll(manifests(project, kind));
            files.add(kind == Kind.UV ? "uv.lock" : "poetry.lock");
        }
        return UpgradeBatch.run(workingCopy, project, decision, files, heartbeat, targets -> kind == Kind.REQUIREMENTS
                ? upgradeRequirements(workingCopy, project, targets, log) : upgradeLocked(workingCopy, project, kind, targets, log));
    }

    /** pyproject.toml, and those of uv workspace members. */
    private static List<String> manifests(Path project, Kind kind) throws IOException {
        Set<String> out = new LinkedHashSet<>(List.of(PYPROJECT));
        if (kind == Kind.UV) {
            for (JsonNode p : PythonLocks.toml(ProjectFiles.read(project, "uv.lock")).path("package")) {
                String folder = PythonLocks.uvFolder(p);
                if (folder != null && !folder.equals(".") && ProjectFiles.exists(project, folder + "/" + PYPROJECT)) out.add(folder + "/" + PYPROJECT);
            }
        }
        return List.copyOf(out);
    }

    private List<Change> upgradeLocked(Path workingCopy, Path project, Kind kind, List<Target> targets, Path log) throws IOException, Refused {
        String lockfile = kind == Kind.UV ? "uv.lock" : "poetry.lock";
        Map<Target, List<String>> declared = new LinkedHashMap<>();
        for (Target t : targets) {
            List<String> edited = new ArrayList<>();
            for (String file : manifests(project, kind)) {
                String text = ProjectFiles.read(project, file);
                String changed = declare(text, t.packageName(), t.toVersion());
                if (changed.equals(text)) continue;
                ProjectFiles.write(project, file, changed);
                edited.add(file);
            }
            declared.put(t, edited);
        }
        List<String> command = new ArrayList<>();
        if (kind == Kind.UV) {
            command.addAll(List.of("uv", "lock"));
            targets.forEach(t -> command.addAll(List.of("--upgrade-package", t.packageName() + "==" + t.toVersion())));
        } else {
            command.addAll(List.of("uvx", "--from", POETRY, "poetry", "update", "--lock", "--no-interaction"));
            targets.forEach(t -> command.add(t.packageName()));
        }
        run(project, log, command);

        List<ParsedModule> after = inventory(project, log).modules();
        List<Change> changes = new ArrayList<>();
        for (Target t : targets) {
            List<String> files = declared.get(t);
            String to = reached(after, t, kind == Kind.UV ? "uv" : "Poetry");
            changes.add(change(workingCopy, project, t, to, files.isEmpty() ? "LOCKFILE" : "MANIFEST", files.isEmpty() ? lockfile : files.getFirst(),
                    files.isEmpty() ? "updated the locked version (the packages that require it accept " + to + ")"
                            : files.size() == 1 ? "updated the declared version" : "updated the version declared in " + String.join(", ", files)));
        }
        return changes;
    }

    /** Raises every declaration of the package in a pyproject.toml, leaving all other text as it was. */
    static String declare(String pyproject, String name, String to) {
        String text = pyproject;
        for (String r : new LinkedHashSet<>(PythonLocks.requirements(PythonLocks.toml(pyproject)))) {
            if (!name.equals(PythonRequirement.name(r))) continue;
            String raised = PythonRequirement.raise(r, to);
            text = text.replace('"' + r + '"', '"' + raised + '"').replace("'" + r + "'", "'" + raised + "'");
        }
        StringBuilder out = new StringBuilder();
        boolean poetry = false;
        Pattern entry = Pattern.compile("(\\s*[\"']?([A-Za-z0-9._-]+)[\"']?\\s*=\\s*(?:\\{.*?\\bversion\\s*=\\s*)?[\"'])([^\"']+)([\"'].*)", Pattern.DOTALL);
        for (String line : text.split("(?<=\n)")) {
            if (line.startsWith("[")) poetry = line.matches("(?s)\\[tool\\.poetry\\.(dependencies|dev-dependencies|group\\.[^\\]]+\\.dependencies)\\].*");
            Matcher m = entry.matcher(line);
            boolean version = !line.matches("(?s)[^=]*=\\s*\\{.*") || line.matches("(?s).*\\{.*\\bversion\\s*=.*");
            if (poetry && version && m.matches() && PythonRequirement.normalise(m.group(2)).equals(name)) {
                out.append(m.group(1)).append(PythonRequirement.raisePoetry(m.group(3), to)).append(m.group(4));
            } else {
                out.append(line);
            }
        }
        return out.toString();
    }

    private List<Change> upgradeRequirements(Path workingCopy, Path project, List<Target> targets, Path log) throws IOException, Refused {
        List<String> files = requirementFiles(project);
        Map<Target, Change> changes = new LinkedHashMap<>();
        Map<String, List<Target>> compiled = new LinkedHashMap<>();
        Set<String> affected = new LinkedHashSet<>();
        for (Target t : targets) {
            Set<String> modules = new LinkedHashSet<>();
            t.findings().forEach(f -> f.paths().forEach(p -> modules.add(p.getFirst())));
            modules.retainAll(files);
            affected.addAll(modules);
            List<String> edited = new ArrayList<>();
            List<String> pins = new ArrayList<>();
            boolean declaredSomewhere = false;
            for (String file : modules) {
                String in = source(project, file);
                if (in != null) compiled.computeIfAbsent(file, k -> new ArrayList<>()).add(t);
                String target = in != null ? in : file;
                String text = ProjectFiles.read(project, target);
                if (in == null && text.contains("--hash=")) {
                    throw new Refused(file + " pins file hashes and has no " + file.replaceFirst("\\.txt$", ".in") + " to regenerate it from.");
                }
                String changed = raiseLines(text, t);
                if (!changed.equals(text)) {
                    ProjectFiles.write(project, target, changed);
                    edited.add(target);
                    declaredSomewhere = true;
                } else if (in == null) {
                    pins.add(file);
                }
            }
            for (String file : pins) {
                if (declaredSomewhere && includes(project, file)) continue;   // it comes from the file that was just edited
                String text = ProjectFiles.read(project, file);
                boolean exact = text.lines().map(PythonAdapter::requirement).filter(l -> PythonRequirement.name(l) != null).allMatch(PythonRequirement::pinned);
                ProjectFiles.write(project, file, text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + t.packageName() + (exact ? "==" : ">=")
                        + t.toVersion() + "  # PatchProof: transitive, " + String.join(", ", RemediationPlanner.ids(t.findings())) + "\n");
            }
            String first = !edited.isEmpty() ? edited.getFirst() : !pins.isEmpty() ? pins.getFirst() : modules.stream().findFirst().orElse(files.getFirst());
            String strategy = !edited.isEmpty() ? "MANIFEST" : !pins.isEmpty() ? "PIN" : "LOCKFILE";
            changes.put(t, change(workingCopy, project, t, t.toVersion(), strategy, first, switch (strategy) {
                case "MANIFEST" -> edited.size() == 1 ? "updated the declared version" : "updated the version declared in " + String.join(", ", edited);
                case "PIN" -> "added a pin (another package brings this one in)";
                default -> "updated the pinned version";
            }));
        }
        for (var e : compiled.entrySet()) {
            List<String> command = new ArrayList<>(List.of("uv", "pip", "compile", source(project, e.getKey()), "-o", e.getKey()));
            if (ProjectFiles.read(project, e.getKey()).contains("--hash=")) command.add("--generate-hashes");
            e.getValue().forEach(t -> command.addAll(List.of("--upgrade-package", t.packageName() + "==" + t.toVersion())));
            run(project, log, command);
        }
        List<ParsedModule> after = new ArrayList<>();
        for (String file : affected) after.add(resolve(project, file, log));
        List<Change> out = new ArrayList<>();
        for (var e : changes.entrySet()) {
            Change c = e.getValue();
            out.add(MavenAdapter.change(e.getKey(), reached(after, e.getKey(), "uv"), c.strategy(), c.file(), c.detail(), via(c.paths()), c.paths()));
        }
        return out;
    }

    private static String raiseLines(String text, Target t) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("(?<=\n)")) {
            String body = line.stripTrailing();
            String r = requirement(body);
            boolean hit = t.packageName().equals(PythonRequirement.name(r));
            out.append(hit ? PythonRequirement.raise(r, t.toVersion()) + body.substring(r.length()) + line.substring(body.length()) : line);
        }
        return out.toString();
    }

    /** The version the project now gets; refuses when the vulnerable one is still there. */
    private static String reached(List<ParsedModule> after, Target t, String tool) throws Refused {
        Set<String> versions = new LinkedHashSet<>();
        after.forEach(m -> m.packages().stream().filter(p -> p.name().equals(t.packageName())).forEach(p -> versions.add(p.version())));
        if (versions.contains(t.fromVersion())) throw new Refused(tool + " still selects " + t.packageName() + " " + t.fromVersion() + ".");
        return versions.isEmpty() || versions.contains(t.toVersion()) ? t.toVersion() : versions.stream().max(VersionScheme.PEP440).orElseThrow();
    }

    /** The direct dependencies that bring the package in. */
    private static List<String> via(List<List<String>> paths) {
        return paths.stream().filter(p -> p.size() > 2).map(p -> p.get(1).substring(0, p.get(1).lastIndexOf('@'))).distinct().toList();
    }

    private static Change change(Path workingCopy, Path project, Target t, String to, String strategy, String file, String detail) {
        List<List<String>> paths = t.findings().stream().flatMap(f -> f.paths().stream()).distinct().toList();
        List<String> via = via(paths);
        return MavenAdapter.change(t, to, strategy, workingCopy.relativize(project.resolve(file)).toString(), detail, via, paths);
    }

    // --- build ---------------------------------------------------------------------------------------------------

    @Override
    public BuildPlan build(Path project, String command) throws IOException {
        List<Step> steps = new ArrayList<>();
        List<String> run = List.of("uv", "run", "--no-project");
        boolean pytest;
        switch (kind(project)) {
            case UV -> {
                String lock = ProjectFiles.read(project, "uv.lock");
                List<String> sync = new ArrayList<>(List.of("uv", "sync", "--frozen"));
                // Plain "uv sync" installs the dev group. Look for the test runner in the other groups and extras too.
                for (JsonNode p : PythonLocks.toml(lock).path("package")) {
                    if (PythonLocks.uvFolder(p) == null || has(p.path("dependencies")) || has(p.path("dev-dependencies").path("dev"))) continue;
                    if (anyHas(p.path("dev-dependencies")) && !sync.contains("--all-groups")) sync.add("--all-groups");
                    if (anyHas(p.path("optional-dependencies")) && !sync.contains("--all-extras")) sync.add("--all-extras");
                }
                steps.add(new Step("install", sync));
                run = List.of("uv", "run", "--frozen", "--no-sync");
                pytest = contains(PythonLocks.uv(lock), "pytest");
            }
            case POETRY -> {
                steps.add(new Step("install", List.of("uvx", "--from", POETRY, "poetry", "install", "--no-interaction")));
                pytest = contains(inventory(project, null).modules(), "pytest");
            }
            default -> {
                List<String> files = requirementFiles(project);
                List<String> install = new ArrayList<>(List.of("uv", "pip", "install"));
                pytest = false;
                for (String f : files) {
                    if (!f.equals(files.getFirst()) && !f.matches("(?i).*(dev|test|ci).*")) continue;
                    install.addAll(List.of("-r", f));
                    pytest |= ProjectFiles.read(project, f).lines().anyMatch(l -> "pytest".equals(PythonRequirement.name(requirement(l.replaceFirst("\\s*\\\\$", "")))));
                }
                steps.add(new Step("install", List.of("uv", "venv", "--allow-existing", ".venv")));
                steps.add(new Step("install", install));
            }
        }
        if (command != null) {
            steps.add(new Step("test", concat(run, BuildRunner.parse(command))));
            return new BuildPlan(steps, null);
        }
        List<String> tests = testFiles(project);
        if (!tests.isEmpty() && pytest) {
            steps.add(new Step("test", concat(run, List.of("python", "-m", "pytest"))));
            return new BuildPlan(steps, null);
        }
        for (String t : tests) {
            if (!t.substring(t.lastIndexOf('/') + 1).startsWith("test") || !ProjectFiles.read(project, t).contains("unittest")) continue;
            String folder = t.contains("/") ? t.substring(0, t.lastIndexOf('/')) : ".";
            steps.add(new Step("test", concat(run, List.of("python", "-m", "unittest", "discover", "-s", folder, "-t", "."))));
            return new BuildPlan(steps, null);
        }
        return new BuildPlan(steps, tests.isEmpty() ? "No test files were found, so only the installation was checked."
                : "There are test files but no pytest among the dependencies, so only the installation was checked. Set a build command to run them.");
    }

    private static boolean has(JsonNode dependencies) {
        for (JsonNode d : dependencies) if (d.path("name").asString("").equals("pytest")) return true;
        return false;
    }

    private static boolean anyHas(JsonNode groups) {
        for (JsonNode g : groups) if (has(g)) return true;
        return false;
    }

    private static boolean contains(List<ParsedModule> modules, String name) {
        return modules.stream().flatMap(m -> m.packages().stream()).anyMatch(p -> p.name().equals(name));
    }

    private static List<String> concat(List<String> a, List<String> b) {
        return Stream.concat(a.stream(), b.stream()).toList();
    }

    private static List<String> testFiles(Path project) throws IOException {
        try (Stream<Path> files = Files.walk(project, 6)) {
            return files.map(p -> project.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> p.matches("(.*/)?(test[^/]*|[^/]+_test)\\.py") && !SKIPPED.matcher(p).matches())
                    .filter(p -> ProjectFiles.exists(project, p)).sorted().toList();
        }
    }

    @Override
    public Sandbox sandbox() {
        return new Sandbox(props.runner().pythonImage(), props.runner().pythonCacheVolume(), "/root/.cache",
                Map.of("CI", "true", "UV_LINK_MODE", "copy", "UV_NO_PROGRESS", "1", "POETRY_VIRTUALENVS_IN_PROJECT", "true",
                        "PYTHONDONTWRITEBYTECODE", "1"),
                Map.of("UV_PYTHON_INSTALL_DIR", "/root/.cache/uv-python"));
    }

    @Override
    public Analysis analyze(String stage, List<String> log) {
        return new Analysis(stage, null, LogExcerpt.of(log));
    }

    /** Wheels and source archives, when the build command makes them. */
    @Override
    public List<Artifact> artifacts(Path workingCopy, Path project) throws IOException {
        Path dist = project.resolve("dist");
        if (!Files.isDirectory(dist, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Artifact> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dist)) {
            for (Path f : files.filter(p -> p.toString().matches(".*\\.(whl|tar\\.gz)")).filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                out.add(new Artifact(workingCopy.relativize(f).toString(), BuiltArtifacts.sha256(f), Files.size(f)));
            }
        }
        return out;
    }
}
