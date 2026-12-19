package dev.margin.ai;

import java.net.URI;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "margin.ai")
public record AiGatewayProperties(
        @NotNull URI baseUrl,
        @NotBlank String internalSecret,
        @Min(1) int connectTimeoutMs,
        @Min(1) int streamTimeoutMs,
        @Valid @NotNull CircuitBreaker circuitBreaker) {

    public record CircuitBreaker(
            @Min(1) int slidingWindowSize,
            @Min(1) int minimumNumberOfCalls,
            @Min(1) int failureRateThreshold,
            @Min(1) long waitDurationInOpenStateMs,
            @Min(1) int permittedCallsInHalfOpenState) {
    }
}
