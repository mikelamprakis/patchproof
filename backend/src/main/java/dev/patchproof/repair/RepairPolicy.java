package dev.patchproof.repair;

import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Which files the repair loop may read and edit. Paths are relative to the Maven project folder; anything that
 * escapes it is refused. Edits are limited to source code and resources. CI, deployment and build files are never
 * edited (the upgrade owns the build files). Test code, security-related code and application configuration may
 * be edited, but the pull request then stays a draft until a person reviews those changes.
 */
public final class RepairPolicy {

    public record Decision(boolean allowed, boolean needsReview, String reason) {
        static Decision refuse(String reason) {
            return new Decision(false, false, reason);
        }

        static Decision review(String reason) {
            return new Decision(true, true, reason);
        }

        static final Decision OK = new Decision(true, false, null);
    }

    private static final Pattern CI_OR_DEPLOY = Pattern.compile(
            "(^|/)(\\.github|\\.gitlab|\\.circleci|\\.buildkite|deploy|deployment|k8s|kubernetes|helm|charts|terraform|infra)/"
                    + "|(^|/)(Jenkinsfile|\\.gitlab-ci\\.ya?ml|azure-pipelines\\.ya?ml|bitbucket-pipelines\\.yml|Dockerfile[^/]*"
                    + "|docker-compose[^/]*|compose\\.ya?ml|Procfile|skaffold\\.ya?ml)$");
    private static final Pattern BUILD = Pattern.compile(
            "(^|/)(pom\\.xml|build\\.gradle(\\.kts)?|settings\\.gradle(\\.kts)?|settings\\.xml|mvnw(\\.cmd)?|gradlew(\\.bat)?)$|(^|/)\\.mvn/");
    private static final Pattern SECRET = Pattern.compile(
            "(^|/)(\\.env[^/]*|[^/]*\\.(pem|key|p12|pfx|jks|keystore|crt)|id_rsa[^/]*|\\.npmrc|\\.netrc|credentials[^/]*)$");
    private static final Pattern SOURCE = Pattern.compile("(^|/)src/(main|test)/(java|kotlin|groovy|scala)/.+\\.(java|kt|groovy|scala)$");
    private static final Pattern RESOURCE = Pattern.compile("(^|/)src/(main|test)/resources/.+\\.(properties|ya?ml|xml|json)$");
    private static final Pattern TEST = Pattern.compile("(^|/)src/test/");
    private static final Pattern NPM_SOURCE = Pattern.compile("\\.(js|jsx|ts|tsx|mjs|cjs|mts|cts|vue|svelte)$");
    private static final Pattern PYTHON_SOURCE = Pattern.compile("\\.py$");
    private static final Pattern GENERATED = Pattern.compile("(^|/)(node_modules|dist|build|\\.venv|venv|site-packages|vendor|\\.next)/|\\.min\\.js$");
    private static final Pattern SCRIPT_BUILD = Pattern.compile("(^|/)(setup|noxfile|tasks|hatch_build)\\.py$|(^|/)[^/]*\\.config\\.[cm]?[jt]s$"
            + "|(^|/)(gulpfile|Gruntfile)[^/]*$|(^|/)(scripts|\\.husky)/");
    private static final Pattern SCRIPT_TEST = Pattern.compile(
            "(^|/)(tests?|__tests__|__mocks__|spec|e2e|cypress)/|\\.(test|spec)\\.[cm]?[jt]sx?$|(^|/)(test_[^/]*|[^/]*_test|conftest)\\.py$");
    private static final Pattern SECURITY = Pattern.compile(
            "(security|auth|crypto|cipher|password|credential|secret|token|permission|acl|login|oauth|jwt|saml|csrf)",
            Pattern.CASE_INSENSITIVE);

    private RepairPolicy() {}

    /** The normalised relative path, or null when it is absolute or escapes the project folder. */
    public static String normalise(String path) {
        if (path == null || path.isBlank() || path.indexOf('\0') >= 0) return null;
        String p = path.strip().replace('\\', '/');
        if (p.startsWith("./")) p = p.substring(2);
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*")) return null;
        Path normal = Path.of(p).normalize();
        String n = normal.toString().replace('\\', '/');
        if (n.isEmpty() || n.equals("..") || n.startsWith("../") || n.contains("/../")) return null;
        return n;
    }

    public static Decision read(String path) {
        String p = normalise(path);
        if (p == null) return Decision.refuse("path must be relative to the project folder and stay inside it");
        if (p.equals(".git") || p.startsWith(".git/")) return Decision.refuse("git metadata is not readable");
        if (SECRET.matcher(p).find()) return Decision.refuse("files that may hold credentials are not readable");
        return Decision.OK;
    }

    public static Decision edit(String path) {
        return edit(path, "Maven");
    }

    /** ecosystem: the OSV name of the project's ecosystem, which decides what counts as source code. */
    public static Decision edit(String path, String ecosystem) {
        Decision read = read(path);
        if (!read.allowed()) return read;
        String p = normalise(path);
        if (CI_OR_DEPLOY.matcher(p).find()) return Decision.refuse("CI and deployment configuration is never edited");
        if (BUILD.matcher(p).find()) return Decision.refuse("build files are managed by the upgrade, not by the repair");
        if (!ecosystem.equals("Maven")) return editScript(p, ecosystem);
        boolean source = SOURCE.matcher(p).find();
        boolean resource = RESOURCE.matcher(p).find();
        if (!source && !resource) return Decision.refuse("only source code and resources under src/ may be edited");
        if (TEST.matcher(p).find()) return Decision.review("test code changed");
        String name = p.toLowerCase(Locale.ROOT);
        if (SECURITY.matcher(name).find()) return Decision.review("security-related code changed");
        if (resource) return Decision.review("application configuration changed");
        return Decision.OK;
    }

    /** JavaScript, TypeScript and Python have no fixed source folder, so the file type and what to avoid decide. */
    private static Decision editScript(String p, String ecosystem) {
        if (GENERATED.matcher(p).find()) return Decision.refuse("installed and generated files are never edited");
        if (SCRIPT_BUILD.matcher(p).find()) return Decision.refuse("build files are managed by the upgrade, not by the repair");
        if (!(ecosystem.equals("npm") ? NPM_SOURCE : PYTHON_SOURCE).matcher(p).find()) {
            return Decision.refuse("only " + (ecosystem.equals("npm") ? "JavaScript and TypeScript" : "Python") + " source files may be edited");
        }
        if (SCRIPT_TEST.matcher(p).find()) return Decision.review("test code changed");
        if (SECURITY.matcher(p).find()) return Decision.review("security-related code changed");
        return Decision.OK;
    }
}
