package dev.patchproof.config;

import dev.patchproof.github.GitHubAppCredentials;
import dev.patchproof.github.GitHubAppSetup;
import dev.patchproof.github.GitHubSignIn;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

/**
 * Operators sign in with a session cookie (form login at /api/auth/login) and send the XSRF-TOKEN cookie back as
 * the X-XSRF-TOKEN header. CI uploads (/api/ingest) authenticate with a per-repository token instead.
 * With the GitHub App's OAuth client configured, operators can also "Sign in with GitHub" (see GitHubSignIn).
 */
@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, PatchProofProperties properties,
                                    GitHubAppCredentials credentials) throws Exception {
        // Always wired: the app (and its OAuth client) may appear at runtime through the one-click setup, so the
        // client registration is looked up per request and is absent until an app with a client secret exists.
        String home = properties.publicUrl();
        ClientRegistrationRepository registrations = id -> GitHubSignIn.REGISTRATION_ID.equals(id)
                ? GitHubSignIn.registration(properties, credentials.app()) : null;
        http.oauth2Login(oauth -> oauth
                .clientRegistrationRepository(registrations)
                .userInfoEndpoint(user -> user.userService(new GitHubSignIn(properties, credentials)))
                .successHandler((req, res, a) -> {
                    var session = req.getSession(false);
                    boolean setup = session != null && session.getAttribute(GitHubAppSetup.RETURN_ATTRIBUTE) != null;
                    if (setup) session.removeAttribute(GitHubAppSetup.RETURN_ATTRIBUTE);
                    res.sendRedirect(home + (setup ? "/setup" : "/"));
                })
                .failureHandler((req, res, e) -> res.sendRedirect(home + "/?signin="
                        + (e instanceof OAuth2AuthenticationException o
                                && GitHubSignIn.DENIED.equals(o.getError().getErrorCode()) ? "denied" : "failed"))));
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/ingest/**", "/api/github/webhook", "/api/github/setup/**", "/mock-osv/**",
                                "/mock-github/**", "/api/auth/csrf", "/api/auth/providers", "/actuator/health").permitAll()
                        .requestMatchers("/api/**", "/actuator/**").authenticated()
                        .anyRequest().permitAll())
                .csrf(csrf -> csrf.spa().ignoringRequestMatchers("/api/ingest/**", "/api/github/webhook", "/mock-osv/**", "/mock-github/**"))
                .formLogin(form -> form
                        .loginProcessingUrl("/api/auth/login")
                        .successHandler((req, res, a) -> res.setStatus(HttpStatus.NO_CONTENT.value()))
                        .failureHandler((req, res, e) -> res.setStatus(HttpStatus.UNAUTHORIZED.value())))
                .logout(logout -> logout
                        .logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler((req, res, a) -> res.setStatus(HttpStatus.NO_CONTENT.value())))
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .httpBasic(basic -> basic.disable());
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    UserDetailsService operators(PatchProofProperties properties, GitHubAppCredentials credentials) {
        List<UserDetails> users = new ArrayList<>();
        for (var op : properties.security().operators()) {
            if (op.username() == null || op.password() == null || !op.password().startsWith("{")) {
                throw new IllegalStateException("operator entries need a username and an encoded password "
                        + "such as {bcrypt}$2y$10$...");
            }
            users.add(User.withUsername(op.username()).password(op.password()).roles("OPERATOR").build());
        }
        if (users.isEmpty() && credentials.fromConfig() && !credentials.app().signInConfigured()) {
            log.warn("No operators configured (patchproof.security.operators) and no GitHub sign-in; "
                    + "nobody can sign in to the dashboard");
        }
        return new InMemoryUserDetailsManager(users);
    }
}
