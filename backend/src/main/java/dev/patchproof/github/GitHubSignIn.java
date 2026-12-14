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
import jakarta.servlet.http.HttpSession;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;

/**
 * "Sign in with GitHub" through the GitHub App's own OAuth client. Signing in proves who the person is; this
 * policy decides whether they are an operator: their login is listed in {@code githubLogins} or was made an
 * operator by the one-click setup, or (when enabled) they can access at least one repository this app is
 * installed on. The browser that just created the app through the setup may also claim it once: the first GitHub
 * user to sign in from that session becomes an operator. Everyone else is refused.
 */
public class GitHubSignIn implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

    public static final String REGISTRATION_ID = "github";
    public static final String DENIED = "not_an_operator";

    private static final Logger log = LoggerFactory.getLogger(GitHubSignIn.class);

    private final DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();
    private final List<String> logins;
    private final boolean allowInstallationMembers;
    private final GitHubAppCredentials credentials;
    private final RestClient http;

    public GitHubSignIn(PatchProofProperties props, GitHubAppCredentials credentials) {
        this.logins = props.security().githubLogins().stream().map(l -> l.toLowerCase(Locale.ROOT)).toList();
        this.allowInstallationMembers = props.security().allowInstallationMembers();
        this.credentials = credentials;
        this.http = RestClient.builder().baseUrl(props.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json").build();
        if (credentials.fromConfig() && credentials.app().signInConfigured() && logins.isEmpty() && !allowInstallationMembers) {
            log.warn("GitHub sign-in is enabled but nobody may use it: set patchproof.security.github-logins "
                    + "or patchproof.security.allow-installation-members");
        }
    }

    /** The OAuth client of the effective app, or null while there is none (the setup has not run yet). */
    public static ClientRegistration registration(PatchProofProperties props, PatchProofProperties.App app) {
        if (!app.signInConfigured()) return null;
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
        boolean listed = logins.contains(login.toLowerCase(Locale.ROOT))
                || GitHubAppCredentials.sameLogin(credentials.operators(), login);
        boolean claimed = !listed && claim(login);
        boolean member = !listed && !claimed && allowInstallationMembers
                && hasInstallation(request.getAccessToken().getTokenValue());
        if (!listed && !claimed && !member) {
            log.info("GitHub user {} signed in but is not an operator", login);
            throw new OAuth2AuthenticationException(new OAuth2Error(DENIED,
                    "GitHub user " + login + " is not a PatchProof operator", null));
        }
        log.info("Operator {} signed in with GitHub ({})", login,
                listed ? "listed" : claimed ? "claimed the new app" : "installation member");
        Map<String, Object> attributes = Map.of("login", login, "id", user.getAttributes().getOrDefault("id", 0),
                "name", String.valueOf(user.getAttributes().getOrDefault("name", login)));
        return new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")), attributes, "login");
    }

    /** The first sign-in from the browser that created the app through the setup makes that user an operator. */
    private boolean claim(String login) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) return false;
        HttpSession session = attrs.getRequest().getSession(false);
        if (session == null) return false;
        Object appId = session.getAttribute(GitHubAppSetup.CLAIM_ATTRIBUTE);
        if (appId == null || credentials.stored().isEmpty() || !appId.equals(credentials.app().id())) return false;
        session.removeAttribute(GitHubAppSetup.CLAIM_ATTRIBUTE);
        credentials.addOperator(login);
        return true;
    }

    /** With a user-to-server token, /user/installations lists only this app's installations the user can access. */
    private boolean hasInstallation(String userToken) {
        JsonNode res = http.get().uri("/user/installations?per_page=1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken).retrieve().body(JsonNode.class);
        return res != null && res.path("total_count").asInt(0) > 0;
    }
}
