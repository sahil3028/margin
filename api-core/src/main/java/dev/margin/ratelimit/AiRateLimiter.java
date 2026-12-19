package dev.margin.ratelimit;

import java.util.List;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class AiRateLimiter {

    private static final String RATE_LIMIT_SCRIPT = """
            local now = redis.call('TIME')
            local seconds = tonumber(now[1])
            local window = tonumber(ARGV[1])
            local capacity = tonumber(ARGV[2])
            local bucket = math.floor(seconds / window)
            local bucket_key = KEYS[1] .. ':' .. bucket
            local count = redis.call('INCR', bucket_key)
            if count == 1 then
                redis.call('EXPIRE', bucket_key, window + 1)
            end
            local retry_after = window - (seconds % window)
            if count <= capacity then
                return {1, capacity - count, retry_after}
            end
            return {0, 0, retry_after}
            """;

    private final StringRedisTemplate redisTemplate;
    private final AiRateLimitProperties properties;
    private final DefaultRedisScript<List> script;
    private final Counter rejectedCounter;

    public AiRateLimiter(StringRedisTemplate redisTemplate,
                         AiRateLimitProperties properties,
                         MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptText(RATE_LIMIT_SCRIPT);
        this.script.setResultType(List.class);
        this.rejectedCounter = Counter.builder("margin.ai.ratelimit.rejected")
                .description("AI gateway requests rejected by the user rate limit")
                .register(meterRegistry);
    }

    public RateLimitDecision acquire(UUID userId) {
        if (!properties.enabled()) {
            return new RateLimitDecision(true, properties.capacity(), properties.capacity(), 0);
        }
        try {
            List<?> result = redisTemplate.execute(
                    script,
                    List.of("margin:rl:ai:" + userId),
                    Integer.toString(properties.windowSeconds()),
                    Integer.toString(properties.capacity()));
            if (result == null || result.size() != 3) {
                throw new IllegalStateException("Redis returned an invalid AI rate-limit decision.");
            }
            boolean allowed = number(result.getFirst()) == 1;
            int remaining = Math.toIntExact(number(result.get(1)));
            long retryAfter = number(result.get(2));
            RateLimitDecision decision = new RateLimitDecision(
                    allowed, properties.capacity(), Math.max(0, remaining), retryAfter);
            if (!allowed) {
                rejectedCounter.increment();
            }
            return decision;
        } catch (DataAccessException exception) {
            throw ApiProblemException.serviceUnavailable("AI rate limiting is temporarily unavailable.");
        }
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString());
    }
}
