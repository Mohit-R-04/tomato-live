package com.tomato.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.exception.ErrorResponse;
import com.tomato.common.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Bonus feature: per-user / per-IP rate limiting.
 *
 * <p>Each route class gets its own token bucket (see {@link RateLimitProperties}). The filter
 * runs after {@code JwtAuthFilter}, so authenticated requests are bucketed by user id and
 * anonymous ones (login, webhook, eval hook) by client IP. Rejections use the same error
 * envelope as every other failure, with HTTP 429, {@code Retry-After} and {@code X-RateLimit-*}
 * headers. The long-lived SSE stream is exempt.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService rateLimitService;
    private final RateLimitProperties properties;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(RateLimitService rateLimitService, RateLimitProperties properties, ObjectMapper objectMapper) {
        this.rateLimitService = rateLimitService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    private record Rule(String name, int limitPerMinute, String subject) {
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        if (!properties.enabled()) {
            return true;
        }
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return true;
        }
        // The tracking stream is long-lived; one connection is not "one request per poll".
        return path.matches("^/api/orders/[^/]+/track$");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        Rule rule = resolveRule(request);
        RateLimitService.Decision decision = rateLimitService.tryAcquire(rule.name() + ":" + rule.subject(), rule.limitPerMinute());
        response.setHeader("X-RateLimit-Limit", String.valueOf(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        if (!decision.allowed()) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ErrorResponse body = ErrorResponse.of(HttpStatus.TOO_MANY_REQUESTS.value(), "RATE_LIMITED",
                    "Rate limit exceeded for this endpoint. Retry after " + decision.retryAfterSeconds() + " second(s).",
                    null, request.getRequestURI());
            objectMapper.writeValue(response.getOutputStream(), body);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private Rule resolveRule(HttpServletRequest request) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        if ("POST".equals(method) && "/api/orders".equals(path)) {
            return new Rule("orders", properties.ordersPerMinute(), userOrIp(request));
        }
        if ("POST".equals(method) && path.matches("^/api/riders/[^/]+/location$")) {
            return new Rule("location", properties.locationPerMinute(), userOrIp(request));
        }
        if ("GET".equals(method) && path.matches("^/api/riders/[^/]+/offers$")) {
            return new Rule("offers", properties.offersPerMinute(), userOrIp(request));
        }
        if ("POST".equals(method) && "/api/auth/login".equals(path)) {
            return new Rule("login", properties.loginPerMinute(), "ip:" + clientIp(request));
        }
        if ("POST".equals(method) && "/api/support/ask".equals(path)) {
            return new Rule("support", properties.supportPerMinute(), userOrIp(request));
        }
        if ("POST".equals(method) && "/api/payments/webhook".equals(path)) {
            return new Rule("webhook", properties.webhookPerMinute(), "ip:" + clientIp(request));
        }
        if ("POST".equals(method) && "/api/eval/actors".equals(path)) {
            return new Rule("eval", properties.evalPerMinute(), "ip:" + clientIp(request));
        }
        return new Rule("default", properties.defaultPerMinute(), userOrIp(request));
    }

    private String userOrIp(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return "user:" + principal.userId();
        }
        return "ip:" + clientIp(request);
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
