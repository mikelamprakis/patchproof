package dev.patchproof.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * In the Docker image the dashboard is bundled into the jar (classpath:/static). Its routes (/setup, /findings/12,
 * …) exist only in the browser, so a page load of one of them gets index.html and React Router takes over. API,
 * OAuth, actuator and mock paths, and anything that looks like a file (has a dot), are left alone. In development
 * there is no bundled dashboard (Vite serves it) and this filter does nothing.
 */
@Component
public class SpaFallbackFilter extends OncePerRequestFilter {

    private static final List<String> SERVER_PATHS = List.of(
            "/api/", "/oauth2/", "/login", "/logout", "/actuator", "/mock-osv", "/mock-github", "/error");

    private final boolean bundled = new ClassPathResource("static/index.html").exists();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!bundled || !"GET".equals(request.getMethod())) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals("/") || path.isEmpty()) return true;   // the welcome page already serves index.html
        if (SERVER_PATHS.stream().anyMatch(path::startsWith)) return true;
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (last.contains(".")) return true;                     // assets and other files
        String accept = request.getHeader("Accept");
        return accept == null || !accept.contains("text/html");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.getRequestDispatcher("/index.html").forward(request, response);
    }
}
