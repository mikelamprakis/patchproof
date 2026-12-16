package dev.patchproof.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("patchproof")
public record PatchProofProperties(
        @DefaultValue("http://localhost:5173") String publicUrl,
        @DefaultValue("../.work") String workDir,
        String dataDir,                    // credentials the one-click setup stores (application.yml: ~/.patchproof)
        @DefaultValue Osv osv,
        @DefaultValue Jobs jobs,
        @DefaultValue Security security,
        @DefaultValue Remediation remediation,
        @DefaultValue Runner runner,
        @DefaultValue GitHub github,
        @DefaultValue Registry registry,
        @DefaultValue Notifications notifications,
        @DefaultValue Triggers triggers,
        @DefaultValue Repair repair,
        @DefaultValue Integration integration,
        @DefaultValue Demo demo) {

    /** OSV API client. Point base-url at the demo mock to replay recorded fixtures. */
    public record Osv(
            @DefaultValue("https://api.osv.dev") String baseUrl,
            @DefaultValue("1000") int batchSize,
            @DefaultValue("3") int maxAttempts,
            @DefaultValue("500ms") Duration retryBackoff,
            @DefaultValue("20s") Duration timeout,
            @DefaultValue("50") int maxPagesPerQuery) {}

    public record Jobs(
            @DefaultValue("true") boolean workerEnabled,
            @DefaultValue("2m") Duration lease,
            @DefaultValue("5s") Duration retryBaseDelay) {}

    /**
     * Who may sign in. Password operators come from {@code operators}. With the GitHub App configured, GitHub
     * users can sign in when their login is in {@code githubLogins}, or, with {@code allowInstallationMembers},
     * when they can access at least one repository the app is installed on.
     */
    public record Security(
            @DefaultValue List<Operator> operators,
            @DefaultValue List<String> githubLogins,
            @DefaultValue("false") boolean allowInstallationMembers) {}

    /** Password must be a Spring encoded value such as {bcrypt}$2y$10$... */
    public record Operator(String username, String password) {}

    public record Remediation(
            @DefaultValue("patchproof/security-upgrades") String branch,
            @DefaultValue("mvn -B -ntp verify") String defaultBuildCommand,
            @DefaultValue("20m") Duration buildTimeout,
            @DefaultValue("10m") Duration resolveTimeout,
            @DefaultValue("PatchProof") String commitAuthorName,
            @DefaultValue("patchproof@users.noreply.local") String commitAuthorEmail) {}

    /**
     * Where repository code runs (dependency resolution and builds). "docker" runs each step in a throwaway
     * container with no credentials and CPU/memory limits; "local" runs the tools directly (tests, trusted repos).
     */
    public record Runner(
            @DefaultValue("docker") String mode,
            @DefaultValue("maven:3.9-eclipse-temurin-21") String image,
            @DefaultValue("patchproof-maven-cache") String cacheVolume,
            @DefaultValue("2") String cpus,
            @DefaultValue("3g") String memory,
            // When PatchProof itself runs in a container, the working copies live in this named volume (mounted
            // at work-dir). Build containers then get just their working copy's folder of it, not a host path.
            String workVolume,
            // npm and Python projects run in their own images; downloads are cached in their own volumes.
            @DefaultValue("node:22-bookworm-slim") String npmImage,
            @DefaultValue("patchproof-npm-cache") String npmCacheVolume,
            @DefaultValue("ghcr.io/astral-sh/uv:python3.13-bookworm-slim") String pythonImage,
            @DefaultValue("patchproof-python-cache") String pythonCacheVolume) {}

    /** GitHub REST/GraphQL endpoints. The demo points them at the in-app mock. */
    public record GitHub(
            @DefaultValue("https://api.github.com") String apiUrl,
            @DefaultValue("https://github.com") String webUrl,
            String token,
            @DefaultValue("false") boolean allowFileCloneUrls,
            @DefaultValue App app) {}

    /**
     * The PatchProof GitHub App. With {@code id} and a private key set, PatchProof uses short-lived installation
     * tokens, syncs the repositories selected in each installation, and accepts webhooks signed with
     * {@code webhookSecret}. {@code clientId}/{@code clientSecret} enable "Sign in with GitHub".
     */
    public record App(
            String id,
            String slug,                       // github.com/apps/<slug>, for the install link
            String privateKeyPath,             // PEM file downloaded from the app settings
            String privateKey,                 // or the PEM itself (e.g. from a secret store)
            String webhookSecret,
            String clientId,
            String clientSecret,
            @DefaultValue("15m") Duration syncInterval,
            @DefaultValue("true") boolean refreshInventory) {

        public boolean configured() {
            return id != null && !id.isBlank()
                    && ((privateKeyPath != null && !privateKeyPath.isBlank()) || (privateKey != null && !privateKey.isBlank()));
        }

        /** The OAuth client belongs to the app: without an app there is no GitHub sign-in. */
        public boolean signInConfigured() {
            return configured() && clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
        }
    }

    public record Registry(@DefaultValue("https://repo1.maven.org/maven2") String mavenUrl,
                           @DefaultValue("https://registry.npmjs.org") String npmUrl,
                           @DefaultValue("https://pypi.org/simple") String pypiUrl) {}

    public record Notifications(
            @DefaultValue List<String> recipients,
            @DefaultValue("PatchProof <patchproof@localhost>") String from) {}

    /**
     * Scheduled and continuous triggers. The scheduler looks for due triggers every tick; a new default-branch
     * inventory brings a continuous trigger's next check forward to change-delay from now.
     */
    public record Triggers(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("30s") Duration tick,
            @DefaultValue("5") int minPollMinutes,
            @DefaultValue("30s") Duration changeDelay) {}

    /**
     * Bounded AI repair of a build that an upgrade broke. provider: none (off), anthropic (Claude; model defaults
     * to claude-opus-5-5, the key comes from api-key or ANTHROPIC_API_KEY), openai (any OpenAI-compatible server at
     * base-url, default OpenAI; model required; the key comes from api-key, or OPENAI_API_KEY for OpenAI itself),
     * or recorded (replays demo/repair-fixtures, for the demo and tests).
     * Repositories opt in individually. The model only proposes edits; PatchProof applies them within the limits
     * below and reruns the original build itself.
     */
    public record Repair(
            @DefaultValue("none") String provider,
            String model,
            @DefaultValue("high") String effort,
            String apiKey,
            @DefaultValue("3") int maxAttempts,
            @DefaultValue("15m") Duration timeLimit,
            @DefaultValue("12") int maxTurns,
            @DefaultValue("60") int maxChangedLines,
            @DefaultValue("100000") int maxFileBytes,
            String recordedFile,
            String baseUrl) {}

    /**
     * Cross-service integration tests in throwaway containers (they always need Docker, whatever runner.mode is).
     * image runs the services' jars, sends the handshakes and runs the test command, so it needs Java, curl, bash
     * and Maven; unset means runner.image. Limits are per container.
     */
    public record Integration(
            String image,
            @DefaultValue("1") String cpus,
            @DefaultValue("512m") String memory,
            @DefaultValue("30s") Duration requestTimeout,
            @DefaultValue("15m") Duration suiteTimeout,
            @DefaultValue("10m") Duration pullTimeout,
            @DefaultValue("10s") Duration ciPollInterval) {}

    public record Demo(@DefaultValue MockOsv mockOsv, @DefaultValue MockGitHub mockGithub) {}

    public record MockOsv(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("../demo/osv-fixtures") String fixturesDir,
            @DefaultValue("day1") String scenario,
            @DefaultValue("1") int pageSize) {}

    /** Local stand-in for GitHub: bare git repositories on disk plus a minimal pull request API. */
    public record MockGitHub(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("../demo/.local-git") String gitRoot) {}
}
