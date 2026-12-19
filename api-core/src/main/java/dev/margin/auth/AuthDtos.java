package dev.margin.auth;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 320) String email,
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(min = 10, max = 128) String password) {
        public RegisterRequest {
            email = normalizeEmail(email);
        }
    }

    public record LoginRequest(
            @NotBlank @Email @Size(max = 320) String email,
            @NotBlank @Size(max = 128) String password) {
        public LoginRequest {
            email = normalizeEmail(email);
        }
    }

    public record UserResponse(UUID id, String email, String displayName) {
    }

    public record CurrentUserResponse(UUID id, String email, String displayName, Instant createdAt) {
    }

    public record AuthResponse(String accessToken, long expiresInSeconds, UserResponse user) {
    }

    private static String normalizeEmail(String email) {
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }
}
