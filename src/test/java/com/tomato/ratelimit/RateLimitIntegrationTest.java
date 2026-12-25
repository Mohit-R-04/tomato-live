package com.tomato.ratelimit;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bonus feature, verified over HTTP: the login endpoint is limited to 30 requests/minute per
 * client IP. A dedicated X-Forwarded-For address keeps this test's bucket isolated from every
 * other test in the suite.
 */
class RateLimitIntegrationTest extends AbstractIntegrationTest {

    private static final String TEST_IP = "203.0.113.77";

    @Test
    void loginIsRateLimitedPerClientIpAndOtherClientsAreUnaffected() {
        Map<String, String> ipHeader = Map.of("X-Forwarded-For", TEST_IP);
        Map<String, Object> wrongLogin = Map.of("email", "nobody-" + TEST_IP + "@example.com", "password", "wrong-password");

        int limitedAt = -1;
        ResponseEntity<String> last = null;
        for (int i = 1; i <= 40; i++) {
            last = send("POST", "/api/auth/login", null, wrongLogin, ipHeader);
            if (last.getStatusCode().value() == 429) {
                limitedAt = i;
                break;
            }
            assertThat(last.getStatusCode().value()).isEqualTo(401);
            assertThat(last.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("30");
        }

        assertThat(limitedAt).as("31st request from the same IP must be rejected with 429").isEqualTo(31);
        JsonNode body = json(last);
        assertThat(body.path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(body.path("status").asInt()).isEqualTo(429);
        assertThat(last.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(last.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("0");

        // a different client IP still gets through
        ResponseEntity<String> other = send("POST", "/api/auth/login", null, wrongLogin,
                Map.of("X-Forwarded-For", "203.0.113.78"));
        assertThat(other.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void authenticatedRequestsCarryRateLimitHeaders() {
        JsonNode actors = createActors(1, 1, 1, 13.0827, 80.2707, 1);
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String riderId = actors.path("riders").get(0).path("id").asText();

        ResponseEntity<String> offers = exchange(org.springframework.http.HttpMethod.GET,
                "/api/riders/" + riderId + "/offers", riderToken, null);
        assertThat(offers.getStatusCode().value()).isEqualTo(200);
        assertThat(offers.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("600");
        assertThat(Integer.parseInt(offers.getHeaders().getFirst("X-RateLimit-Remaining"))).isBetween(0, 599);
    }
}
