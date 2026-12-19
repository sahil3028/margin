package dev.margin.api;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final JdbcClient jdbcClient;

    public HealthController(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @GetMapping("/api/v1/health")
    public HealthResponse health() {
        jdbcClient.sql("SELECT 1").query(Integer.class).single();
        return new HealthResponse("ok", "api-core");
    }

    public record HealthResponse(String status, String service) {
    }
}
