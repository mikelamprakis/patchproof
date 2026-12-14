package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The GitHub App identity PatchProof acts as. It comes from one of two places:
 * <ul>
 *   <li>the configuration ({@code patchproof.github.app.*}), when an app ID and private key are set there; or</li>
 *   <li>the one-click setup (see {@link GitHubAppSetup}), which has GitHub create the app from a manifest and
 *       stores what GitHub hands back in {@code <data-dir>/github-app/}: {@code app.json} and
 *       {@code private-key.pem}, both readable by the owner only.</li>
 * </ul>
 * Configuration wins. Callers ask {@link #app()} each time instead of keeping a copy, so credentials created by the
 * setup take effect without a restart. A webhook secret set in the configuration overrides the stored one (for
 * turning webhooks on later); the sync interval and inventory switch always come from the configuration.
 */
@Component
public class GitHubAppCredentials {

    /** What the setup stored. Secrets stay on disk and in memory; they are never returned by the API. */
    public record Stored(String id, String slug, String name, String htmlUrl, String ownerLogin, String ownerType,
                         String clientId, String clientSecret, String webhookSecret, List<String> operators,
                         String createdAt) {}

    private static final Logger log = LoggerFactory.getLogger(GitHubAppCredentials.class);

    private final PatchProofProperties.App configured;
    private final ObjectMapper json;
    private final Path dir;
    private final AtomicReference<PatchProofProperties.App> current = new AtomicReference<>();
    private volatile Stored stored;

    @Autowired
    public GitHubAppCredentials(PatchProofProperties props, ObjectMapper json) {
        this.configured = props.github().app();
        this.json = json;
        this.dir = props.dataDir() == null || props.dataDir().isBlank() ? null : Path.of(props.dataDir()).resolve("github-app");
        current.set(configured);
        if (!configured.configured() && dir != null) load();
    }

    /** The effective app settings. */
    public PatchProofProperties.App app() {
        return current.get();
    }

    public boolean configured() {
        return app().configured();
    }

    /** True when the app comes from the configuration file, which the setup never overrides. */
    public boolean fromConfig() {
        return configured.configured();
    }

    public Optional<Stored> stored() {
        return fromConfig() ? Optional.empty() : Optional.ofNullable(stored);
    }

    /** GitHub logins the setup made operators: the personal account that owns the app, and whoever claimed it. */
    public List<String> operators() {
        Stored s = stored;
        return fromConfig() || s == null || s.operators() == null ? List.of() : s.operators();
    }

    Path directory() {
        return dir;
    }

    /**
     * Stores the app GitHub created from the manifest (the answer of POST /app-manifests/{code}/conversions) and
     * switches to it. Refuses when an app is already configured: replacing one is a deliberate act (delete the
     * stored folder or change the configuration), never a side effect of a stray callback.
     */
    synchronized Stored save(JsonNode conversion) {
        if (configured()) throw new IllegalStateException("a GitHub App is already configured");
        if (dir == null) throw new IllegalStateException("patchproof.data-dir is not set");
        String pem = conversion.path("pem").asString("");
        if (!conversion.hasNonNull("id") || pem.isBlank()) throw new IllegalStateException("GitHub returned no app ID or key");
        GitHubAppAuth.loadKey(pem);   // fail now, not at the first sync, if the key is unusable
        String ownerType = conversion.path("owner").path("type").asString("User");
        String ownerLogin = conversion.path("owner").path("login").asString(null);
        List<String> operators = new ArrayList<>();
        if ("User".equals(ownerType) && ownerLogin != null) operators.add(ownerLogin);
        Stored s = new Stored(conversion.get("id").asString(), conversion.path("slug").asString(null),
                conversion.path("name").asString(null), conversion.path("html_url").asString(null), ownerLogin, ownerType,
                conversion.path("client_id").asString(null), conversion.path("client_secret").asString(null),
                conversion.path("webhook_secret").asString(null), operators, Instant.now().toString());
        try {
            Files.createDirectories(dir);
            ownerOnly(dir, "rwx------");
            write(dir.resolve("private-key.pem"), pem);
            write(dir.resolve("app.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(s));
        } catch (IOException e) {
            throw new IllegalStateException("cannot store the GitHub App credentials in " + dir, e);
        }
        apply(s);
        log.info("GitHub App {} ({}) created by the one-click setup; credentials stored in {}", s.slug(), s.id(), dir);
        return s;
    }

    /** Adds a GitHub login to the operators the setup stored (the person who claims a freshly created app). */
    synchronized void addOperator(String login) {
        Stored s = stored;
        if (s == null || fromConfig()) return;
        List<String> ops = new ArrayList<>(s.operators() == null ? List.of() : s.operators());
        if (ops.stream().anyMatch(o -> o.equalsIgnoreCase(login))) return;
        ops.add(login);
        Stored updated = new Stored(s.id(), s.slug(), s.name(), s.htmlUrl(), s.ownerLogin(), s.ownerType(), s.clientId(),
                s.clientSecret(), s.webhookSecret(), ops, s.createdAt());
        try {
            write(dir.resolve("app.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(updated));
        } catch (IOException e) {
            throw new IllegalStateException("cannot update " + dir.resolve("app.json"), e);
        }
        stored = updated;
        log.info("GitHub user {} claimed PatchProof and is now an operator", login);
    }

    private void load() {
        Path file = dir.resolve("app.json");
        if (!Files.isRegularFile(file)) return;
        try {
            Stored s = json.readValue(Files.readString(file), Stored.class);
            if (!Files.isRegularFile(dir.resolve("private-key.pem"))) {
                log.warn("{} has no private-key.pem next to it; ignoring the stored GitHub App", file);
                return;
            }
            apply(s);
            log.info("Using the GitHub App {} ({}) stored by the one-click setup in {}", s.slug(), s.id(), dir);
        } catch (Exception e) {
            log.warn("Cannot read the stored GitHub App in {}: {}", dir, e.getMessage());
        }
    }

    private void apply(Stored s) {
        stored = s;
        boolean secretOverride = configured.webhookSecret() != null && !configured.webhookSecret().isBlank();
        current.set(new PatchProofProperties.App(s.id(), s.slug(), dir.resolve("private-key.pem").toString(), null,
                secretOverride ? configured.webhookSecret() : s.webhookSecret(), s.clientId(), s.clientSecret(),
                configured.syncInterval(), configured.refreshInventory()));
    }

    /** Writes owner-only, then moves into place, so a crash never leaves a half-written credential behind. */
    private static void write(Path file, String content) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        ownerOnly(tmp, "rw-------");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void ownerOnly(Path path, String perms) throws IOException {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX file system (Windows): rely on the user profile's ACLs
        }
    }

    static boolean sameLogin(List<String> logins, String login) {
        String l = login.toLowerCase(Locale.ROOT);
        return logins.stream().anyMatch(x -> x.toLowerCase(Locale.ROOT).equals(l));
    }
}
