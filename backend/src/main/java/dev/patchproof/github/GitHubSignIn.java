package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * "Sign in with GitHub" through the GitHub App's own OAuth client. Signing in proves who the person is; this
 * policy decides whether they are an operator: their login is listed in {@code githubLogins}, or (when enabled)
 * they can access at least one repository this app is installed on. Everyone else is refused.
 */
public class GitHubSignIn implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

    public static final String REGISTRATION_ID = "github";
    public static final String DENIED = "not_an_operator";

    private static final Logger log = LoggerFactory.getLogger(GitHubSignIn.class);

    private final DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();
    private final List<String> logins;
    private final boolean allowInstallationMembers;
    private final RestClient http;

    public GitHubSignIn(PatchProofProperties props) {
        this.logins = props.security().githubLogins().stream().map(l -> l.toLowerCase(Locale.ROOT)).toList();
        this.allowInstallationMembers = props.security().allowInstallationMembers();
        this.http = RestClient.builder().baseUrl(props.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json").build();
        if (logins.isEmpty() && !allowInstallationMembers) {
            log.warn("GitHub sign-in is enabled but nobody may use it: set patchproof.security.github-logins "
                    + "or patchproof.security.allow-installation-members");
        }
    }

    public static ClientRegistration registration(PatchProofProperties props) {
        var app = props.github().app();
        return ClientRegistration.withRegistrationId(REGISTRATION_ID)
                .clientId(app.clientId())
                .clientSecret(app.clientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri(props.github().webUrl() + "/login/oauth/authorize")
                .tokenUri(props.github().webUrl() + "/login/oauth/access_token")
                .userInfoUri(props.github().apiUrl() + "/user")
                .userNameAttributeName("login")
                .clientName("GitHub")
                .build();
    }

    @Override
    public OAuth2User loadUser(OAuth2UserRequest request) {
        OAuth2User user = delegate.loadUser(request);
        String login = String.valueOf(user.getAttributes().get("login"));
        boolean listed = logins.contains(login.toLowerCase(Locale.ROOT));
        boolean member = !listed && allowInstallationMembers && hasInstallation(request.getAccessToken().getTokenValue());
        if (!listed && !member) {
            log.info("GitHub user {} signed in but is not an operator", login);
            throw new OAuth2AuthenticationException(new OAuth2Error(DENIED,
                    "GitHub user " + login + " is not a PatchProof operator", null));
        }
        log.info("Operator {} signed in with GitHub ({})", login, listed ? "listed" : "installation member");
        Map<String, Object> attributes = Map.of("login", login, "id", user.getAttributes().getOrDefault("id", 0),
                "name", String.valueOf(user.getAttributes().getOrDefault("name", login)));
        return new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")), attributes, "login");
    }

    /** With a user-to-server token, /user/installations lists only this app's installations the user can access. */
    private boolean hasInstallation(String userToken) {
        JsonNode res = http.get().uri("/user/installations?per_page=1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken).retrieve().body(JsonNode.class);
        return res != null && res.path("total_count").asInt(0) > 0;
    }
}
