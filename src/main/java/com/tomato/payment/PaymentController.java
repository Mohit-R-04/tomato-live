package com.tomato.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Signed payment provider webhook")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Payment provider webhook (HMAC-SHA256 signed, idempotent by event id)",
            description = "Header X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>. "
                    + "Forged signatures and stale timestamps are 401; replayed event ids return 200 with status=duplicate.")
    public PaymentService.WebhookResult webhook(@RequestBody String rawBody,
                                                @RequestHeader(value = "X-Signature", required = false) String signature) {
        return paymentService.handle(rawBody, signature);
    }
}
