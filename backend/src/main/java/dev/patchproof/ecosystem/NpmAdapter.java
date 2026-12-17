package dev.patchproof.ecosystem;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.ecosystem.UpgradeBatch.Refused;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.BuildRunner.Sandbox;
import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.remediation.RemediationPlanner.Target;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * npm, with its lockfile and workspaces. The inventory only reads the lockfile. An upgrade of a direct dependency
 * edits package.json. For a transitive one the lockfile entry is enough when every package that requires it accepts
 * the new version; otherwise package.json gets an "overrides" entry for just the packages that insist on
 * the old one. npm itself
 * writes the lockfile, without running any package's install scripts.
 */
@Component
public class NpmAdapter implements EcosystemAdapter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> LOCKFILES = List.of("npm-shrinkwrap.json", "package-lock.json");
    private static final List<String> LOCK = List.of("npm", "install", "--package-lock-only", "--ignore-scripts", "--no-audit", "--no-fund");
    private static final Pattern SIMPLE = Pattern.compile("\\s*(\\^|~|>=|=)?\\s*v?\\d+\\.\\d+\\.\\d+[-+.0-9A-Za-z]*\\s*");

    private final BuildRunner builds;
    private final PackageRegistries registries;
    private final PatchProofProperties props;

    public NpmAdapter(BuildRunner builds, PackageRegistries registries, PatchProofProperties props) {
        this.builds = builds;
        this.registries = registries;
        this.props = props;
    }

    @Override
    public String ecosystem() {
        return "npm";
    }

    @Override
    public String describe() {
        return "npm (package.json with package-lock.json)";
    }

    @Override
    public boolean isProject(Path dir) {
        return ProjectFiles.exists(dir, "package.json") && lockfile(dir) != null;
    }

    /** Workspaces share the lockfile above them, so a folder with its own lockfile is its own project. */
    @Override
    public boolean standsAlone(Path dir) {
        return isProject(dir);
    }

    @Override
    public String missing(Path dir) {
        if (!ProjectFiles.exists(dir, "package.json") || lockfile(dir) != null) return null;
        for (var other : Map.of("yarn.lock", "Yarn", "pnpm-lock.yaml", "pnpm", "bun.lock", "Bun").entrySet()) {
            if (ProjectFiles.exists(dir, other.getKey())) {
                return "This is a " + other.getValue() + " project. PatchProof supports npm projects with a package-lock.json.";
            }
        }
        return "package.json has no package-lock.json next to it. Commit the lockfile so the installed versions are known.";
    }

    private static String lockfile(Path dir) {
        return LOCKFILES.stream().filter(f -> ProjectFiles.exists(dir, f)).findFirst().orElse(null);
    }

    private static NpmLock lock(Path project) throws IOException {
        return new NpmLock(ProjectFiles.read(project, lockfile(project)));
    }

    @Override
    public Inventory inventory(Path project, Path log) throws IOException {
        try {
            return new Inventory(true, null, lock(project).modules());
        } catch (IllegalArgumentException e) {
            return Inventory.failed(e.getMessage());
        }
    }

    @Override
    public List<String> publishedVersions(String packageName) {
        return registries.npmVersions(packageName);
    }

    @Override
    public Evidence registryEvidence(String packageName) {
        return new Evidence("Registry metadata", registries.npmUrl(packageName));
    }

    @Override
    public Evidence releaseEvidence(String packageName, String version) {
        return new Evidence("Release " + version + " on npm", "https://www.npmjs.com/package/" + packageName + "/v/" + version);
    }

    // --- upgrades ------------------------------------------------------------------------------------------------

    @Override
    public Plan apply(Path workingCopy, Path project, Decision decision, Path log, Runnable heartbeat) throws IOException {
        Set<String> files = new LinkedHashSet<>();
        for (String folder : lock(project).projects()) files.add(manifest(folder));
        files.add(lockfile(project));
        return UpgradeBatch.run(workingCopy, project, decision, files, heartbeat, targets -> upgrade(workingCopy, project, targets, log));
    }

    private static String manifest(String folder) {
        return folder.isEmpty() ? "package.json" : folder + "/package.json";
    }

    private List<Change> upgrade(Path workingCopy, Path project, List<Target> targets, Path log) throws IOException, Refused {
        NpmLock before = lock(project);
        Set<String> manifests = new LinkedHashSet<>();
        before.projects().forEach(f -> manifests.add(manifest(f)));
        Map<String, String> original = ProjectFiles.save(project, manifests);
        // Given a range, npm installs the newest version in it. Ask for exactly the chosen one first; npm then keeps it.
        Map<Target, List<String>> declared = new LinkedHashMap<>();
        for (Target t : targets) declared.put(t, declare(project, before, t, true));
        relock(project, log);
        Map<String, String> exact = ProjectFiles.save(project, manifests);
        ProjectFiles.restore(project, original);
        for (Target t : targets) declare(project, before, t, false);
        if (!exact.equals(ProjectFiles.save(project, manifests))) relock(project, log);

        // Copies that other packages bring in: move them with an override, then see which ones npm keeps without it.
        List<Target> transitive = new ArrayList<>(targets.stream().filter(t -> present(project, t)).toList());
        Set<Target> overridden = new LinkedHashSet<>();
        if (!transitive.isEmpty()) {
            String plain = ProjectFiles.read(project, "package.json");
            NpmLock vulnerable = lock(project);
            override(project, plain, transitive, vulnerable);
            forget(project, transitive);
            relock(project, log);
            requireGone(project, transitive);
            String forced = ProjectFiles.read(project, lockfile(project));
            ProjectFiles.write(project, "package.json", plain);
            relock(project, log);
            overridden.addAll(transitive.stream().filter(t -> present(project, t)).toList());
            if (!overridden.isEmpty()) {
                ProjectFiles.write(project, lockfile(project), forced);
                override(project, plain, List.copyOf(overridden), vulnerable);
                relock(project, log);
            }
        }
        requireGone(project, targets);

        List<Change> changes = new ArrayList<>();
        for (Target t : targets) {
            List<String> edited = declared.get(t);
            List<List<String>> paths = t.findings().stream().flatMap(f -> f.paths().stream()).distinct().toList();
            List<String> via = paths.stream().filter(p -> p.size() > 2).map(p -> p.get(1).substring(0, p.get(1).lastIndexOf('@'))).distinct().toList();
            String strategy;
            String file;
            String detail;
            if (!edited.isEmpty()) {
                strategy = "MANIFEST";
                file = edited.getFirst();
                detail = (edited.size() == 1 ? "updated the declared version" : "updated the version declared in " + String.join(", ", edited))
                        + (overridden.contains(t) ? ", and added an override for the copy other packages bring in" : "");
            } else if (overridden.contains(t)) {
                strategy = "OVERRIDE";
                file = "package.json";
                detail = "added an override (" + String.join(", ", before.requirers(t.packageName(), t.fromVersion()).stream()
                        .map(before::name).distinct().toList()) + " does not accept " + t.toVersion() + ")";
            } else {
                strategy = "LOCKFILE";
                file = lockfile(project);
                detail = "updated the locked version (the packages that require it accept " + t.toVersion() + ")";
            }
            changes.add(MavenAdapter.change(t, t.toVersion(), strategy, workingCopy.relativize(project.resolve(file)).toString(), detail, via, paths));
        }
        return changes;
    }

    /** Raises the version wherever package.json itself asks for the vulnerable one. Returns the edited files. */
    private static List<String> declare(Path project, NpmLock lock, Target t, boolean exactly) throws IOException, Refused {
        Set<String> edited = new TreeSet<>();
        for (String folder : lock.projects()) {
            String file = manifest(folder);
            String text = ProjectFiles.read(project, file);
            String changed = text;
            JsonNode manifest = JSON.readTree(text);
            for (String section : NpmLock.SECTIONS) {
                for (var d : manifest.path(section).properties()) {
                    String to = lock.resolve(folder, d.getKey());
                    if (to == null || !lock.name(to).equals(t.packageName()) || !lock.version(to).equals(t.fromVersion())) continue;
                    changed = JsonText.put(changed, section, d.getKey(), exactly ? exact(d.getValue().asString(""), t.toVersion())
                            : raise(d.getValue().asString(""), t.toVersion()));
                }
            }
            if (!changed.equals(text)) {
                ProjectFiles.write(project, file, changed);
                edited.add(file);
            }
        }
        return List.copyOf(edited);
    }

    private static String exact(String spec, String to) throws Refused {
        raise(spec, to);   // refuses what does not come from the registry
        return spec.startsWith("npm:") ? spec.substring(0, spec.lastIndexOf('@') + 1) + to : to;
    }

    /** Keeps the way the version was written (^, ~, exact). Anything more complex becomes a ^ range. */
    static String raise(String spec, String to) throws Refused {
        if (spec.startsWith("npm:") && spec.lastIndexOf('@') > 4) {
            int at = spec.lastIndexOf('@') + 1;
            return spec.substring(0, at) + raise(spec.substring(at), to);
        }
        if (spec.contains(":") || spec.contains("/")) throw new Refused("it is installed from " + spec + ", not from the npm registry.");
        Matcher m = SIMPLE.matcher(spec);
        return (m.matches() ? m.group(1) == null ? "" : m.group(1) : "^") + to;
    }

    /**
     * Overrides the version for the packages that require the vulnerable one, not for everybody. (The other way to
     * limit an override, "name@version", gives npm 10 a lockfile that its own "npm ci" rejects.)
     */
    private static void override(Path project, String manifest, List<Target> targets, NpmLock vulnerable) throws IOException, Refused {
        String text = manifest;
        JsonNode existing = JSON.readTree(manifest).path("overrides");
        for (Target t : targets) {
            if (existing.path(t.packageName()).isString()) {
                text = JsonText.put(text, "overrides", t.packageName(), t.toVersion());
                continue;
            }
            for (String folder : vulnerable.requirers(t.packageName(), t.fromVersion())) {
                String parent = vulnerable.name(folder);
                String key = existing.has(parent) || !vulnerable.several(parent) ? parent : parent + "@" + vulnerable.version(folder);
                if (existing.path(key).isString()) {
                    throw new Refused("package.json already has an override for " + parent + ", which requires " + t.packageName() + "; change it by hand.");
                }
                text = JsonText.put(text, List.of("overrides", key, t.packageName()), t.toVersion());
            }
        }
        ProjectFiles.write(project, "package.json", text);
    }

    /** Before version 11, npm does not apply a new override to a package that the lockfile already has. */
    private static void forget(Path project, List<Target> targets) throws IOException {
        String file = lockfile(project);
        NpmLock lock = new NpmLock(ProjectFiles.read(project, file));
        ObjectNode root = (ObjectNode) JSON.readTree(ProjectFiles.read(project, file));
        ObjectNode packages = (ObjectNode) root.get("packages");
        for (String folder : List.copyOf(packages.propertyNames())) {
            if (folder.contains("node_modules/") && targets.stream().anyMatch(t -> t.packageName().equals(lock.name(folder))
                    && t.fromVersion().equals(lock.version(folder)))) packages.remove(folder);
        }
        root.remove("dependencies");   // the copy that lockfileVersion 2 keeps for npm 6; npm writes it again
        ProjectFiles.write(project, file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    private void relock(Path project, Path log) throws IOException, Refused {
        new SandboxTool(builds, props).run(sandbox(), project, log, LOCK);
    }

    private static boolean present(Path project, Target t) {
        try {
            return lock(project).contains(t.packageName(), t.fromVersion());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void requireGone(Path project, List<Target> targets) throws Refused {
        for (Target t : targets) {
            if (present(project, t)) throw new Refused("npm still installs " + t.packageName() + " " + t.fromVersion() + ".");
        }
    }

    // --- build ---------------------------------------------------------------------------------------------------

    @Override
    public BuildPlan build(Path project, String command) throws IOException {
        List<Step> steps = new ArrayList<>();
        boolean installs = command != null && command.matches("npm (ci|install|i)\\b.*");
        if (!installs) steps.add(new Step("install", List.of("npm", "ci", "--no-audit", "--no-fund")));
        if (command != null) {
            steps.add(new Step(installs ? "build" : "test", BuildRunner.parse(command)));
            return new BuildPlan(steps, null);
        }
        JsonNode manifest = JSON.readTree(ProjectFiles.read(project, "package.json"));
        boolean workspaces = !manifest.path("workspaces").isMissingNode();
        boolean builds = script(manifest, "build");
        boolean tests = script(manifest, "test");
        if (builds) steps.add(new Step("compile", List.of("npm", "run", "build")));
        else if (workspaces) steps.add(new Step("compile", List.of("npm", "run", "build", "--workspaces", "--if-present")));
        if (tests) steps.add(new Step("test", List.of("npm", "test")));
        else if (workspaces) steps.add(new Step("test", List.of("npm", "test", "--workspaces", "--if-present")));
        return new BuildPlan(steps, tests || workspaces ? null
                : "package.json has no test script, so only the installation" + (builds ? " and the build were" : " was") + " checked.");
    }

    private static boolean script(JsonNode manifest, String name) {
        String script = manifest.path("scripts").path(name).asString("");
        return !script.isBlank() && !script.contains("no test specified");
    }

    @Override
    public Sandbox sandbox() {
        return new Sandbox(props.runner().npmImage(), props.runner().npmCacheVolume(), "/root/.npm",
                Map.of("CI", "true", "npm_config_update_notifier", "false"), Map.of());
    }

    @Override
    public Analysis analyze(String stage, List<String> log) {
        return new Analysis(stage, null, LogExcerpt.of(log));
    }

    @Override
    public List<Artifact> artifacts(Path workingCopy, Path project) {
        return List.of();
    }
}
