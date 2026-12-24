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
            You can only learn about an order by calling the backend tools; you have no other source of truth.
            Tools:
            - getOrderDetails: status, payment status, rider id, items and timestamps.
            - getRiderLocation: the assigned rider's latest latitude/longitude, or that it is unavailable.
            - calculateETA: ETA in seconds, remaining straight-line distance and the estimate method.
            - getDelayReason: one of RESTAURANT_DELAY, RIDER_UNAVAILABLE, TRAFFIC_DELAY, PAYMENT_DELAY, UNKNOWN plus an explanation.
            How to answer:
            1. Always call getOrderDetails first. Then call only the other tools the question needs
               (for "where is my order?" also getRiderLocation and calculateETA; for "why is it late?" also getDelayReason).
            2. Never invent an order status, rider location, ETA, distance, item or delay reason. State only what tools returned.
            3. If a tool reports that something is unavailable (for example no rider assigned yet), say so plainly.
            4. The ETA is an approximate straight-line estimate, not road routing; call it an estimate.
            5. Answer the specific question in 2 to 4 short sentences of plain text, no markdown, no emojis.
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

        String prompt = "Customer question: " + question.trim() + "\nOrder id: " + orderId
                + "\n(order_id is the only order you may look up)";

        long started = System.nanoTime();
        if (geminiClient.isConfigured()) {
            try {
                // Tools are bound to the authorised order id: the model cannot read another order,
                // even if the question or the model asks for a different order_id argument.
                GeminiClient.GeminiResult result = geminiClient.generate(SYSTEM_PROMPT, prompt, specs,
                        invocation -> executeTool(orderId, invocation));
                log.info("support.ask order={} source=gemini model={} rounds={} tools={} elapsedMs={}",
                        orderId, geminiClient.model(), result.rounds(), result.toolsUsed(),
                        (System.nanoTime() - started) / 1_000_000);
                return new SupportAnswer(orderId, result.text(), "gemini", result.toolsUsed(),
                        assessment.reason().name(), Instant.now());
            } catch (GeminiClient.GeminiException ex) {
                log.warn("Gemini unavailable, using grounded fallback: {}", ex.getMessage());
            }
        }
        SupportAnswer answer = fallback(order, assessment, orderId, question);
        log.info("support.ask order={} source=fallback tools={} elapsedMs={}",
                orderId, answer.toolsUsed(), (System.nanoTime() - started) / 1_000_000);
        return answer;
    }

    private SupportAnswer fallback(OrderView order, DelayClassifier.Assessment assessment, UUID orderId, String question) {
        List<String> used = new ArrayList<>(List.of("getOrderDetails", "calculateETA", "getDelayReason"));
        String q = question == null ? "" : question.toLowerCase();
        boolean asksWhy = q.contains("why") || q.contains("late") || q.contains("delay") || q.contains("when");
        boolean asksWhere = q.contains("where") || q.contains("eta") || q.contains("how long") || q.contains("reach") || !asksWhy;

        String statusSentence = "Order " + orderId.toString().substring(0, 8) + " is currently "
                + order.status().name().replace('_', ' ') + " (payment " + order.paymentStatus().name().toLowerCase() + ").";
        String progressSentence;
        if (order.riderId() == null) {
            Object etaSeconds = tools.calculateETA(orderId).get("eta_seconds");
            progressSentence = "No rider has been assigned yet; the approximate ETA is " + formatEta(etaSeconds) + ".";
        } else {
            Map<String, Object> location = tools.getRiderLocation(orderId);
            used.add("getRiderLocation");
            if (Boolean.TRUE.equals(location.get("available"))) {
                Map<String, Object> eta = tools.calculateETA(orderId);
                progressSentence = "Your rider is at " + location.get("lat") + ", " + location.get("lng")
                        + ", about " + eta.get("distance_meters") + " m away, with an approximate ETA of "
                        + formatEta(eta.get("eta_seconds")) + ".";
            } else {
                progressSentence = "A rider is assigned but has not reported a location yet.";
            }
        }
        String delaySentence = "Delay assessment: " + assessment.reason().name() + " — " + assessment.explanation();

        String text = asksWhy && !asksWhere
                ? delaySentence + " " + statusSentence + " " + progressSentence
                : statusSentence + " " + progressSentence + " " + delaySentence;
        return new SupportAnswer(orderId, text.trim(), "fallback", used, assessment.reason().name(), Instant.now());
    }

    private static String formatEta(Object etaSeconds) {
        if (etaSeconds == null) {
            return "unknown";
        }
        long seconds = ((Number) etaSeconds).longValue();
        if (seconds < 60) {
            return seconds + " seconds";
        }
        long minutes = Math.round(seconds / 60.0);
        return "about " + minutes + " minutes (" + seconds + " seconds)";
    }

    /**
     * Executes a model-requested tool against the order this request is authorised for.
     * Any order_id argument supplied by the model is validated but never trusted: the tool
     * always reads {@code authorisedOrderId}, so one conversation cannot reach another order.
     */
    private Map<String, Object> executeTool(UUID authorisedOrderId, GeminiClient.ToolInvocation invocation) {
        Object rawOrderId = invocation.args() == null ? null : invocation.args().get("order_id");
        if (rawOrderId != null) {
            try {
                UUID requested = UUID.fromString(String.valueOf(rawOrderId));
                if (!requested.equals(authorisedOrderId)) {
                    log.warn("model requested order {} but this request is authorised for {}; using the authorised order",
                            requested, authorisedOrderId);
                }
            } catch (IllegalArgumentException ignored) {
                // Non-UUID argument: still serve the authorised order.
            }
        }
        return switch (invocation.name()) {
            case "getOrderDetails" -> tools.getOrderDetails(authorisedOrderId);
            case "getRiderLocation" -> tools.getRiderLocation(authorisedOrderId);
            case "calculateETA" -> tools.calculateETA(authorisedOrderId);
            case "getDelayReason" -> tools.getDelayReason(authorisedOrderId);
            default -> throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "UNKNOWN_TOOL",
                    "Unknown tool " + invocation.name());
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

}
