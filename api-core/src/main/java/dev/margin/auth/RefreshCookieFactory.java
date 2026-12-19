package dev.margin.auth;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class RefreshCookieFactory {

    private final String cookieName;
    private final boolean secure;
    private final String sameSite;
    private final long ttlDays;

    public RefreshCookieFactory(
            @Value("${margin.security.refresh.cookie-name:margin_refresh_token}") String cookieName,
            @Value("${margin.security.refresh.cookie-secure:false}") boolean secure,
            @Value("${margin.security.refresh.cookie-same-site:Lax}") String sameSite,
            @Value("${margin.security.refresh.ttl-days:14}") long ttlDays) {
        this.cookieName = cookieName;
        this.secure = secure;
        this.sameSite = sameSite;
        this.ttlDays = ttlDays;
    }

    public String name() {
        return cookieName;
    }

    public ResponseCookie issue(String rawToken) {
        return ResponseCookie.from(cookieName, rawToken)
                .httpOnly(true)
                .secure(secure)
                .sameSite(sameSite)
                .path("/api/v1/auth")
                .maxAge(Duration.ofDays(ttlDays))
                .build();
    }

    public ResponseCookie clear() {
        return ResponseCookie.from(cookieName, "")
                .httpOnly(true)
                .secure(secure)
                .sameSite(sameSite)
                .path("/api/v1/auth")
                .maxAge(Duration.ZERO)
                .build();
    }
}
