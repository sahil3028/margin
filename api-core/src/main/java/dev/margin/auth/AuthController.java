package dev.margin.auth;

import java.net.URI;
import java.util.Arrays;

import dev.margin.api.ApiProblemException;
import dev.margin.auth.AuthDtos.AuthResponse;
import dev.margin.auth.AuthDtos.CurrentUserResponse;
import dev.margin.auth.AuthDtos.LoginRequest;
import dev.margin.auth.AuthDtos.RegisterRequest;
import dev.margin.security.CurrentUser;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final RefreshCookieFactory cookieFactory;
    private final CurrentUser currentUser;

    public AuthController(AuthService authService, RefreshCookieFactory cookieFactory,
                          CurrentUser currentUser) {
        this.authService = authService;
        this.cookieFactory = cookieFactory;
        this.currentUser = currentUser;
    }

    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        AuthService.IssuedSession session = authService.register(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/v1/auth/me"))
                .header(HttpHeaders.SET_COOKIE, cookieFactory.issue(session.refreshToken()).toString())
                .body(session.response());
    }

    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthService.IssuedSession session = authService.login(request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookieFactory.issue(session.refreshToken()).toString())
                .body(session.response());
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refresh(HttpServletRequest request, HttpServletResponse response) {
        String rawToken = findCookie(request);
        try {
            AuthService.IssuedSession session = authService.refresh(rawToken);
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, cookieFactory.issue(session.refreshToken()).toString())
                    .body(session.response());
        } catch (ApiProblemException exception) {
            if (exception.clearRefreshCookie()) {
                response.addHeader(HttpHeaders.SET_COOKIE, cookieFactory.clear().toString());
            }
            throw exception;
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        authService.logout(findCookie(request));
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookieFactory.clear().toString())
                .build();
    }

    @GetMapping("/me")
    public CurrentUserResponse me() {
        return authService.currentUser(currentUser.id());
    }

    private String findCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        return Arrays.stream(cookies)
                .filter(cookie -> cookieFactory.name().equals(cookie.getName()))
                .map(Cookie::getValue)
                .findFirst()
                .orElse(null);
    }
}
