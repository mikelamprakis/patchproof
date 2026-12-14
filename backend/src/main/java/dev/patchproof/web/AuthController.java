package dev.patchproof.web;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.github.GitHubAppCredentials;
import java.security.Principal;
import java.util.Map;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final PatchProofProperties properties;
    private final GitHubAppCredentials credentials;

    public AuthController(PatchProofProperties properties, GitHubAppCredentials credentials) {
        this.properties = properties;
        this.credentials = credentials;
    }

    /** Issues the XSRF-TOKEN cookie; the dashboard calls this before signing in. */
    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    /** Which sign-in methods the login page should offer, and whether the GitHub App still needs setting up. Public. */
    @GetMapping("/providers")
    public Map<String, Boolean> providers() {
        return Map.of("password", !properties.security().operators().isEmpty(),
                "github", credentials.app().signInConfigured(),
                "setup", !credentials.configured());
    }

    @GetMapping("/me")
    public Map<String, String> me(Principal principal) {
        return Map.of("username", principal.getName());
    }
}
