package dev.patchproof.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GitHubAppAuthTest {

    static KeyPair pair;

    @BeforeAll
    static void keys() throws Exception {
        var gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        pair = gen.generateKeyPair();
    }

    @Test
    void readsThePkcs1KeyGitHubHandsOut() {
        // GitHub's .pem is PKCS#1 ("BEGIN RSA PRIVATE KEY"); Java only reads PKCS#8, so the loader wraps it.
        byte[] pkcs8 = pair.getPrivate().getEncoded();
        byte[] pkcs1 = innerPkcs1(pkcs8);
        String pem = "-----BEGIN RSA PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pkcs1) + "\n-----END RSA PRIVATE KEY-----\n";
        assertThat(GitHubAppAuth.loadKey(pem).getEncoded()).isEqualTo(pkcs8);
        assertThat(GitHubAppAuth.publicKeyOf(GitHubAppAuth.loadKey(pem))).isEqualTo(pair.getPublic());
    }

    @Test
    void appJwtIsRs256SignedAndShortLived() throws Exception {
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";
        var props = new dev.patchproof.config.PatchProofProperties(null, null, null, null, null, null, null, null,
                new dev.patchproof.config.PatchProofProperties.GitHub("https://api.github.com", "https://github.com", null, false,
                        new dev.patchproof.config.PatchProofProperties.App("12345", "pp", null, pem, null, null, null,
                                java.time.Duration.ofMinutes(15), true)), null, null, null, null, null, null);
        var json = JsonMapper.builder().build();
        String jwt = new GitHubAppAuth(props, json).appJwt();

        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        JsonNode header = json.readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertThat(header.get("alg").asString()).isEqualTo("RS256");
        assertThat(claims.get("iss").asString()).isEqualTo("12345");
        assertThat(claims.get("exp").asLong() - claims.get("iat").asLong()).isLessThanOrEqualTo(600);

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    void webhookSignatureMatchesGitHubsDocumentedExample() {
        // https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries#testing-the-webhook-payload-validation
        byte[] body = "Hello, World!".getBytes(StandardCharsets.UTF_8);
        String expected = "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17";
        assertThat(WebhookSignature.sign("It's a Secret to Everybody", body)).isEqualTo(expected);
        assertThat(WebhookSignature.valid("It's a Secret to Everybody", body, expected)).isTrue();
        assertThat(WebhookSignature.valid("wrong secret", body, expected)).isFalse();
        assertThat(WebhookSignature.valid("It's a Secret to Everybody", "Hello".getBytes(), expected)).isFalse();
        assertThat(WebhookSignature.valid("It's a Secret to Everybody", body, null)).isFalse();
        assertThat(WebhookSignature.valid("", body, expected)).isFalse();
    }

    /** Extracts the OCTET STRING payload (the PKCS#1 key) from a PKCS#8 PrivateKeyInfo. */
    private static byte[] innerPkcs1(byte[] pkcs8) {
        int i = 0;
        i = skipHeader(pkcs8, i);               // outer SEQUENCE
        i += 3;                                  // INTEGER 0
        i += 2 + (pkcs8[i + 1] & 0xff);          // AlgorithmIdentifier SEQUENCE
        int start = skipHeader(pkcs8, i);        // OCTET STRING
        return Arrays.copyOfRange(pkcs8, start, pkcs8.length);
    }

    private static int skipHeader(byte[] der, int i) {
        int len = der[i + 1] & 0xff;
        return i + 2 + (len >= 0x80 ? len & 0x7f : 0);
    }
}
