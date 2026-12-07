package dev.patchproof.config;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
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
 * The GitHub App OAuth sign-in replaces the configured operator list in a later milestone.
 */
@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/ingest/**", "/mock-osv/**", "/api/auth/csrf",
                                "/actuator/health").permitAll()
                        .requestMatchers("/api/**", "/actuator/**").authenticated()
                        .anyRequest().permitAll())
                .csrf(csrf -> csrf.spa().ignoringRequestMatchers("/api/ingest/**", "/mock-osv/**"))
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
    UserDetailsService operators(PatchProofProperties properties) {
        List<UserDetails> users = new ArrayList<>();
        for (var op : properties.security().operators()) {
            if (op.username() == null || op.password() == null || !op.password().startsWith("{")) {
                throw new IllegalStateException("operator entries need a username and an encoded password "
                        + "such as {bcrypt}$2y$10$...");
            }
            users.add(User.withUsername(op.username()).password(op.password()).roles("OPERATOR").build());
        }
        if (users.isEmpty()) {
            log.warn("No operators configured (patchproof.security.operators); nobody can sign in to the dashboard");
        }
        return new InMemoryUserDetailsManager(users);
    }
}
