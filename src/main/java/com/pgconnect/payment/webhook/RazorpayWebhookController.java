package com.pgconnect.payment.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pgconnect.payment.core.MarketplaceService;
import com.pgconnect.payment.gateway.RazorpayClient;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.UUID;

@RestController
public class RazorpayWebhookController {
    private final RazorpayClient gateway;
    private final MarketplaceService service;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public RazorpayWebhookController(RazorpayClient gateway,MarketplaceService service,JdbcTemplate jdbc,ObjectMapper mapper) {
        this.gateway=gateway; this.service=service; this.jdbc=jdbc; this.mapper=mapper;
    }
    @PostMapping("/api/v1/webhooks/razorpay")
    public void webhook(@RequestBody String body,@RequestHeader(value="X-Razorpay-Signature",required=false) String signature) {
        gateway.verifyWebhook(body,signature);
        try {
            var payload=mapper.readTree(body).path("payload");
            String order=payload.path("payment").path("entity").path("order_id").asText();
            if (!order.isBlank()) for (UUID id:jdbc.queryForList("SELECT id FROM marketplace_checkouts WHERE gateway_order_id=?",UUID.class,order)) service.reconcile(id);
            String refund=payload.path("refund").path("entity").path("id").asText();
            if (!refund.isBlank()) for (UUID id:jdbc.queryForList("SELECT id FROM marketplace_refunds WHERE gateway_refund_id=?",UUID.class,refund)) service.processRefund(id);
        } catch (JsonProcessingException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid webhook JSON",e); }
    }
}
