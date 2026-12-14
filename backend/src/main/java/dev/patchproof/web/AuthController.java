package dev.patchproof.web;

import dev.patchproof.config.PatchProofProperties;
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

    public AuthController(PatchProofProperties properties) {
        this.properties = properties;
    }

    /** Issues the XSRF-TOKEN cookie; the dashboard calls this before signing in. */
    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    /** Which sign-in methods the login page should offer. Public. */
    @GetMapping("/providers")
    public Map<String, Boolean> providers() {
        return Map.of("password", !properties.security().operators().isEmpty(),
                "github", properties.github().app().signInConfigured());
    }

    @GetMapping("/me")
    public Map<String, String> me(Principal principal) {
        return Map.of("username", principal.getName());
    }
}
