package dev.margin.security;

import java.util.UUID;

import dev.margin.api.ApiProblemException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class CurrentUser {

    public UUID id() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuthentication) {
            String subject = jwtAuthentication.getToken().getSubject();
            if (subject == null || subject.isBlank()) {
                throw ApiProblemException.unauthorized("The access token subject is invalid.");
            }
            try {
                return UUID.fromString(subject);
            } catch (IllegalArgumentException ignored) {
                throw ApiProblemException.unauthorized("The access token subject is invalid.");
            }
        }
        throw ApiProblemException.unauthorized("Authentication is required.");
    }
}
