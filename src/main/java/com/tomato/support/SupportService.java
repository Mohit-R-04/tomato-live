package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.common.exception.ApiException;
import com.tomato.common.security.AuthPrincipal;
import com.tomato.config.TomatoProperties;
import com.tomato.customer.CustomerService;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderView;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import com.tomato.tracking.EtaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Answers customer questions strictly from tool output. When Gemini is configured the
 * model must call the tools before it can answer; when it is not configured (or fails)
 * a deterministic answer is assembled from the very same tool results.
 */
@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's customer support assistant for a food delivery service.
            Rules:
            1. Always call getOrderDetails before answering anything about an order.
            2. Use getRiderLocation, calculateETA and getDelayReason when the question needs them.
            3. Never invent an order status, rider location, ETA or delay reason. Only state facts returned by tools.
            4. If a tool says information is unavailable, say clearly that it is unavailable.
            5. ETA is an approximate straight-line estimate, not road routing; describe it as an estimate.
            6. Answer in 2 to 4 short sentences, plain text, no markdown.
            """;

    private final OrderQueryPort orderPort;
    private final OrderToolService tools;
    private final GeminiClient geminiClient;
    private final EtaService etaService;
    private final DelayClassifier delayClassifier;
    private final CustomerService customerService;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final TomatoProperties properties;
    private final TransactionTemplate txTemplate;

    public SupportService(OrderQueryPort orderPort, OrderToolService tools, GeminiClient geminiClient,
                          EtaService etaService, DelayClassifier delayClassifier, CustomerService customerService,
                          RestaurantService restaurantService, RiderService riderService, TomatoProperties properties,
                          PlatformTransactionManager transactionManager) {
        this.orderPort = orderPort;
        this.tools = tools;
        this.geminiClient = geminiClient;
        this.etaService = etaService;
        this.delayClassifier = delayClassifier;
        this.customerService = customerService;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public record SupportAnswer(UUID orderId, String answer, String source, List<String> toolsUsed,
                                String delayReason, Instant generatedAt) {
    }

    public SupportAnswer ask(AuthPrincipal principal, UUID orderId, String question) {
        OrderView order = orderPort.getView(orderId);
        assertCanAsk(principal, order);

        DelayClassifier.Assessment assessment = delayClassifier.classify(order, Instant.now());
        persistDelayReason(orderId, assessment.reason().name());

        List<GeminiClient.ToolSpec> specs = List.of(
                new GeminiClient.ToolSpec("getOrderDetails", "Fetch status, payment status, rider id, items and timestamps for an order"),
                new GeminiClient.ToolSpec("getRiderLocation", "Fetch the assigned rider's latest latitude and longitude for an order, if available"),
                new GeminiClient.ToolSpec("calculateETA", "Calculate the current ETA in seconds and remaining distance for an order"),
                new GeminiClient.ToolSpec("getDelayReason", "Classify why an order is delayed: RESTAURANT_DELAY, RIDER_UNAVAILABLE, TRAFFIC_DELAY, PAYMENT_DELAY or UNKNOWN"));

        String prompt = "Customer question: " + question.trim() + "\nOrder id: " + orderId;

        if (geminiClient.isConfigured()) {
            try {
                GeminiClient.GeminiResult result = geminiClient.generate(SYSTEM_PROMPT, prompt, specs, this::executeTool);
                return new SupportAnswer(orderId, result.text(), "gemini", result.toolsUsed(), assessment.reason().name(), Instant.now());
            } catch (GeminiClient.GeminiException ex) {
                log.warn("Gemini unavailable, using grounded fallback: {}", ex.getMessage());
            }
        }
        return fallback(order, assessment, orderId);
    }

    private SupportAnswer fallback(OrderView order, DelayClassifier.Assessment assessment, UUID orderId) {
        List<String> used = new ArrayList<>(List.of("getOrderDetails", "calculateETA", "getDelayReason"));
        StringBuilder answer = new StringBuilder();
        answer.append("Order ").append(orderId.toString().substring(0, 8)).append(" is currently ")
                .append(order.status().name().replace('_', ' ')).append(" (payment ")
                .append(order.paymentStatus().name().toLowerCase()).append("). ");

        if (order.riderId() == null) {
            String etaText = tools.calculateETA(orderId).get("eta_seconds") == null ? "unknown"
                    : String.valueOf(tools.calculateETA(orderId).get("eta_seconds"));
            answer.append("No rider has been assigned yet; the approximate ETA is ").append(etaText).append(" seconds. ");
        } else {
            Map<String, Object> location = tools.getRiderLocation(orderId);
            used.add("getRiderLocation");
            if (Boolean.TRUE.equals(location.get("available"))) {
                Map<String, Object> eta = tools.calculateETA(orderId);
                answer.append("Your rider is at ").append(location.get("lat")).append(", ").append(location.get("lng"))
                        .append(", about ").append(eta.get("distance_meters")).append(" m away, with an approximate ETA of ")
                        .append(eta.get("eta_seconds")).append(" seconds. ");
            } else {
                answer.append("A rider is assigned but has not reported a location yet. ");
            }
        }
        answer.append("Delay assessment: ").append(assessment.reason().name()).append(" — ").append(assessment.explanation());
        return new SupportAnswer(orderId, answer.toString().trim(), "fallback", used, assessment.reason().name(), Instant.now());
    }

    private Map<String, Object> executeTool(GeminiClient.ToolInvocation invocation) {
        UUID targetOrder;
        Object rawOrderId = invocation.args() == null ? null : invocation.args().get("order_id");
        if (rawOrderId == null) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "MISSING_ORDER_ID", "order_id argument is required");
        }
        try {
            targetOrder = UUID.fromString(String.valueOf(rawOrderId));
        } catch (IllegalArgumentException ex) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_ORDER_ID", "order_id must be a UUID");
        }
        return switch (invocation.name()) {
            case "getOrderDetails" -> tools.getOrderDetails(targetOrder);
            case "getRiderLocation" -> tools.getRiderLocation(targetOrder);
            case "calculateETA" -> tools.calculateETA(targetOrder);
            case "getDelayReason" -> tools.getDelayReason(targetOrder);
            default -> throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "UNKNOWN_TOOL", "Unknown tool " + invocation.name());
        };
    }

    private void assertCanAsk(AuthPrincipal principal, OrderView order) {
        boolean allowed = switch (principal.role()) {
            case ADMIN -> true;
            case CUSTOMER -> customerService.isOwner(order.customerId(), principal.userId());
            case RESTAURANT -> restaurantService.isOwner(order.restaurantId(), principal.userId());
            case RIDER -> riderService.findByUserId(principal.userId()).map(r -> r.getId().equals(order.riderId())).orElse(false);
        };
        if (!allowed) {
            throw ApiException.forbidden("You do not have access to support for this order");
        }
    }

    private void persistDelayReason(UUID orderId, String reason) {
        try {
            txTemplate.executeWithoutResult(status -> orderPort.updateDelayReason(orderId, reason));
        } catch (Exception ex) {
            log.debug("could not persist delay reason for order {}: {}", orderId, ex.getMessage());
        }
    }

    @SuppressWarnings("unused")
    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
