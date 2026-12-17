package dev.patchproof.mock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/** Opens the stand-ins' own paths, which the application itself knows nothing about. */
@Configuration
@ConditionalOnProperty(prefix = "patchproof.mock.osv", name = "enabled", havingValue = "true")
class MockSecurity {

    @Bean
    @Order(1)
    SecurityFilterChain mockFilterChain(HttpSecurity http) throws Exception {
        return http.securityMatcher("/mock-osv/**", "/mock-github/**")
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).csrf(csrf -> csrf.disable()).build();
    }
}
