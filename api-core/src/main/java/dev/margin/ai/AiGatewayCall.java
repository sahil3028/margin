package dev.margin.ai;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.margin.ratelimit.RateLimitDecision;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.http.HttpHeaders;

/** A circuit-breaker permission and response metadata reserved before an upstream request starts. */
public final class AiGatewayCall {

    private final CircuitBreaker circuitBreaker;
    private final RateLimitDecision rateLimit;
    private final W3cTraceContext trace;
    private final HttpHeaders responseHeaders;
    private final long startedNanos;
    private final AtomicBoolean resolved = new AtomicBoolean();

    AiGatewayCall(CircuitBreaker circuitBreaker,
                  RateLimitDecision rateLimit,
                  W3cTraceContext trace,
                  HttpHeaders responseHeaders) {
        this.circuitBreaker = circuitBreaker;
        this.rateLimit = rateLimit;
        this.trace = trace;
        this.responseHeaders = responseHeaders;
        this.startedNanos = System.nanoTime();
    }

    public RateLimitDecision rateLimit() {
        return rateLimit;
    }

    public W3cTraceContext trace() {
        return trace;
    }

    public HttpHeaders responseHeaders() {
        return HttpHeaders.readOnlyHttpHeaders(responseHeaders);
    }

    public void onSuccess() {
        if (resolved.compareAndSet(false, true)) {
            circuitBreaker.onSuccess(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void onError(Throwable error) {
        if (resolved.compareAndSet(false, true)) {
            circuitBreaker.onError(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS, error);
        }
    }

    public boolean releasePermission() {
        if (resolved.compareAndSet(false, true)) {
            circuitBreaker.releasePermission();
            return true;
        }
        return false;
    }

    public boolean isResolved() {
        return resolved.get();
    }
}
