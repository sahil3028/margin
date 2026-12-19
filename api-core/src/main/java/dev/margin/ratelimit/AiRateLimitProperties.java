package dev.margin.ratelimit;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "margin.ratelimit.ai")
public record AiRateLimitProperties(boolean enabled, @Min(1) int capacity, @Min(1) int windowSeconds) {
}
