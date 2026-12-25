package com.tomato.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Per-minute token-bucket limits, per authenticated user (or per client IP for anonymous
 * endpoints). Defaults are deliberately generous: a rider pings every 5 s (12/min) and polls
 * offers a few times a second, while a 100-rider simulation stays well inside every bucket.
 */
@ConfigurationProperties(prefix = "tomato.rate-limit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("600") int defaultPerMinute,
        @DefaultValue("120") int ordersPerMinute,
        @DefaultValue("120") int locationPerMinute,
        @DefaultValue("600") int offersPerMinute,
        @DefaultValue("30") int loginPerMinute,
        @DefaultValue("20") int supportPerMinute,
        @DefaultValue("1200") int webhookPerMinute,
        @DefaultValue("30") int evalPerMinute) {
}
