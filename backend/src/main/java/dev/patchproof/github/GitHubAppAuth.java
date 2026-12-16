package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Authenticates as the GitHub App: a JWT signed with the app's private key (valid 9 minutes) is exchanged for
 * installation tokens (valid 1 hour). Tokens for repository work are narrowed to that one repository and the
 * three permissions remediation needs. Tokens are cached until five minutes before they expire and never stored.
 */
@Component
public class GitHubAppAuth {

    /** What a remediation token may do: push the branch, open and edit the PR, set the commit status. */
    static final Map<String, String> REPO_PERMISSIONS = Map.of(
            "contents", "write", "pull_requests", "write", "statuses", "write", "metadata", "read");

    /** A separate token for integration tests in CI, so that no other work can start workflows. */
    static final Map<String, String> ACTIONS_PERMISSIONS = Map.of("actions", "write", "metadata", "read");

    private record Cached(String token, Instant expiresAt) {}

    private final GitHubAppCredentials credentials;
    private final RestClient http;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private volatile PrivateKey key;
    private volatile PatchProofProperties.App keyFor;   // the app settings the key and cached tokens belong to

    @org.springframework.beans.factory.annotation.Autowired
    public GitHubAppAuth(PatchProofProperties props, GitHubAppCredentials credentials, ObjectMapper json) {
        this(props, credentials, json, Clock.systemUTC());
    }

    GitHubAppAuth(PatchProofProperties props, ObjectMapper json) {
        this(props, new GitHubAppCredentials(props, json), json, Clock.systemUTC());
    }

    GitHubAppAuth(PatchProofProperties props, GitHubAppCredentials credentials, ObjectMapper json, Clock clock) {
        this.credentials = credentials;
        this.json = json;
        this.clock = clock;
        this.http = RestClient.builder().baseUrl(props.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .build();
    }

    public boolean configured() {
        return credentials.configured();
    }

    /** A JWT identifying the app itself, for /app endpoints. */
    public String appJwt() {
        PrivateKey signingKey = privateKey();
        Instant now = clock.instant();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iat", now.minusSeconds(60).getEpochSecond());   // tolerate clock drift
        claims.put("exp", now.plus(Duration.ofMinutes(9)).getEpochSecond());
        claims.put("iss", keyFor.id());
        String header = b64(json.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT")));
        String payload = b64(json.writeValueAsBytes(claims));
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(signingKey);
            signer.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
            return header + "." + payload + "." + b64(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot sign the GitHub App JWT", e);
        }
    }

    /** A token for the whole installation (listing its repositories). */
    public String installationToken(long installationId) {
        return token(installationId, null, null);
    }

    /** A token limited to one repository and the remediation permissions. */
    public String repositoryToken(long installationId, String repoName) {
        return token(installationId, repoName, REPO_PERMISSIONS);
    }

    /** A token limited to one repository's workflow runs. */
    public String actionsToken(long installationId, String repoName) {
        return token(installationId, repoName, ACTIONS_PERMISSIONS);
    }

    public void forget(long installationId) {
        cache.keySet().removeIf(k -> k.startsWith(installationId + "/"));
    }

    private String token(long installationId, String repoName, Map<String, String> permissions) {
        String cacheKey = installationId + "/" + (repoName == null ? "*" : repoName)
                + (permissions == ACTIONS_PERMISSIONS ? "/actions" : "");
        Cached cached = cache.get(cacheKey);
        if (cached != null && cached.expiresAt().isAfter(clock.instant().plus(Duration.ofMinutes(5)))) {
            return cached.token();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (repoName != null) {
            body.put("repositories", List.of(repoName));
            body.put("permissions", permissions);
        }
        JsonNode res = http.post().uri("/app/installations/{id}/access_tokens", installationId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + appJwt())
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
        if (res == null || !res.hasNonNull("token")) throw new IllegalStateException("GitHub returned no installation token");
        Cached fresh = new Cached(res.get("token").asString(), Instant.parse(res.path("expires_at").asString(
                clock.instant().plus(Duration.ofMinutes(55)).toString())));
        cache.put(cacheKey, fresh);
        return fresh.token();
    }

    /** The app's key, reloaded (and cached tokens dropped) when the app settings change, e.g. after the setup. */
    PrivateKey privateKey() {
        PatchProofProperties.App app = credentials.app();
        PrivateKey k = key;
        if (k == null || keyFor != app) {
            synchronized (this) {
                if (key == null || keyFor != app) {
                    cache.clear();
                    key = loadKey(pem(app));
                    keyFor = app;
                }
                k = key;
            }
        }
        return k;
    }

    private static String pem(PatchProofProperties.App app) {
        if (app.privateKey() != null && !app.privateKey().isBlank()) return app.privateKey();
        try {
            return Files.readString(Path.of(app.privateKeyPath()));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the GitHub App private key at " + app.privateKeyPath(), e);
        }
    }

    // --- PEM ---------------------------------------------------------------------------------------------------

    /** Reads the PKCS#1 key GitHub hands out ("BEGIN RSA PRIVATE KEY") or a PKCS#8 one ("BEGIN PRIVATE KEY"). */
    public static PrivateKey loadKey(String pem) {
        boolean pkcs1 = pem.contains("BEGIN RSA PRIVATE KEY");
        String base64 = pem.replaceAll("-----(BEGIN|END) (RSA )?PRIVATE KEY-----", "").replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(base64);
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs1 ? wrapPkcs1(der) : der));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("the GitHub App private key is not a valid RSA key", e);
        }
    }

    public static java.security.PublicKey publicKeyOf(PrivateKey key) {
        RSAPrivateCrtKey crt = (RSAPrivateCrtKey) key;
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** PrivateKeyInfo { version 0, AlgorithmIdentifier { rsaEncryption, NULL }, OCTET STRING { pkcs1 } }. */
    static byte[] wrapPkcs1(byte[] pkcs1) {
        byte[] version = {0x02, 0x01, 0x00};
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00};
        byte[] octets = der(0x04, pkcs1);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(version);
        body.writeBytes(algorithm);
        body.writeBytes(octets);
        return der(0x30, body.toByteArray());
    }

    private static byte[] der(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 0x80) {
            out.write(len);
        } else {
            byte[] lenBytes = java.math.BigInteger.valueOf(len).toByteArray();
            int start = lenBytes[0] == 0 ? 1 : 0;
            out.write(0x80 | (lenBytes.length - start));
            out.write(lenBytes, start, lenBytes.length - start);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
