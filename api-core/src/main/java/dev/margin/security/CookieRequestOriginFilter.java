package dev.margin.security;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;

import dev.margin.api.ProblemDetails;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/** Validates browser request metadata only where the refresh cookie authenticates a request. */
public final class CookieRequestOriginFilter extends OncePerRequestFilter {

    private static final String REFRESH_PATH = "/api/v1/auth/refresh";
    private static final String LOGOUT_PATH = "/api/v1/auth/logout";

    private final Set<String> allowedOrigins;
    private final ObjectMapper objectMapper;

    public CookieRequestOriginFilter(String configuredOrigins, ObjectMapper objectMapper) {
        this.allowedOrigins = Arrays.stream(configuredOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String requestPath = request.getRequestURI().substring(request.getContextPath().length());
        return !("POST".equalsIgnoreCase(request.getMethod())
                && (REFRESH_PATH.equals(requestPath) || LOGOUT_PATH.equals(requestPath)));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (origin == null || "null".equalsIgnoreCase(origin) || !allowedOrigins.contains(origin)) {
            reject(request, response, "The request Origin is not allowed.");
            return;
        }

        boolean crossSite = Collections.list(request.getHeaders("Sec-Fetch-Site")).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim)
                .anyMatch(value -> "cross-site".equalsIgnoreCase(value));
        if (crossSite) {
            reject(request, response, "Cross-site cookie requests are not allowed.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, String detail) throws IOException {
        ProblemDetail problem = ProblemDetails.create(HttpStatus.FORBIDDEN, "Forbidden", detail, request);
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
