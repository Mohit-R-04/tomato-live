package com.tomato.support;

import com.tomato.common.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "AI customer support grounded in live order data")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    public record AskRequest(@NotNull UUID orderId, @NotBlank @Size(max = 1000) String question) {
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask a question about an order",
            description = "The answer is produced only from backend tool calls (order details, rider location, ETA, delay reason). "
                    + "source is 'gemini' when the model answered, 'fallback' when a deterministic answer assembled from the same tools was returned.")
    public SupportService.SupportAnswer ask(@Valid @RequestBody AskRequest request) {
        return supportService.ask(SecurityUtils.current(), request.orderId(), request.question());
    }
}
