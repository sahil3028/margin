package dev.margin.ai;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.margin.ratelimit.AiRateLimitProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AiGatewayProperties.class, AiRateLimitProperties.class})
public class AiGatewayConfiguration {

    @Bean
    CircuitBreakerRegistry aiCircuitBreakerRegistry(AiGatewayProperties properties) {
        AiGatewayProperties.CircuitBreaker settings = properties.circuitBreaker();
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(settings.slidingWindowSize())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .failureRateThreshold(settings.failureRateThreshold())
                .waitDurationInOpenState(Duration.ofMillis(settings.waitDurationInOpenStateMs()))
                .permittedNumberOfCallsInHalfOpenState(settings.permittedCallsInHalfOpenState())
                .build();
        return CircuitBreakerRegistry.of(config);
    }

    @Bean
    SmartInitializingSingleton bindAiCircuitBreakerMetrics(CircuitBreakerRegistry registry,
                                                            MeterRegistry meterRegistry) {
        return () -> TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
    }

    @Bean(name = "aiGatewayVirtualExecutor", destroyMethod = "close")
    ExecutorService aiGatewayVirtualExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    HttpClient aiGatewayHttpClient(AiGatewayProperties properties,
                                   @Qualifier("aiGatewayVirtualExecutor") ExecutorService executor) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .executor(executor)
                .build();
    }
}
