package dev.margin.api;

import org.springframework.http.HttpStatus;

public final class ApiProblemException extends RuntimeException {

    private final HttpStatus status;
    private final String title;
    private final boolean clearRefreshCookie;

    public ApiProblemException(HttpStatus status, String title, String detail) {
        this(status, title, detail, false);
    }

    public ApiProblemException(HttpStatus status, String title, String detail, boolean clearRefreshCookie) {
        super(detail);
        this.status = status;
        this.title = title;
        this.clearRefreshCookie = clearRefreshCookie;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    public boolean clearRefreshCookie() {
        return clearRefreshCookie;
    }

    public static ApiProblemException badRequest(String detail) {
        return new ApiProblemException(HttpStatus.BAD_REQUEST, "Bad Request", detail);
    }

    public static ApiProblemException unauthorized(String detail) {
        return new ApiProblemException(HttpStatus.UNAUTHORIZED, "Unauthorized", detail);
    }

    public static ApiProblemException unauthorized(String detail, boolean clearRefreshCookie) {
        return new ApiProblemException(HttpStatus.UNAUTHORIZED, "Unauthorized", detail, clearRefreshCookie);
    }

    public static ApiProblemException forbidden(String detail) {
        return new ApiProblemException(HttpStatus.FORBIDDEN, "Forbidden", detail);
    }

    public static ApiProblemException notFound(String detail) {
        return new ApiProblemException(HttpStatus.NOT_FOUND, "Not Found", detail);
    }

    public static ApiProblemException conflict(String detail) {
        return new ApiProblemException(HttpStatus.CONFLICT, "Conflict", detail);
    }

    public static ApiProblemException badGateway(String detail) {
        return new ApiProblemException(HttpStatus.BAD_GATEWAY, "Bad Gateway", detail);
    }

    public static ApiProblemException serviceUnavailable(String detail) {
        return new ApiProblemException(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", detail);
    }
}
