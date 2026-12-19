package com.pgconnect.payment.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Component
public class RazorpayClient {
    private final RestClient http;
    private final boolean enabled;
    private final String keyId,webhookSecret;
    public RazorpayClient(@Value("${razorpay.key-id:}") String keyId,
                          @Value("${razorpay.key-secret:}") String secret,
                          @Value("${razorpay.webhook-secret:}") String webhookSecret,
                          @Value("${razorpay.test-checkout-enabled:false}") boolean enabled) {
        if (enabled && (!keyId.startsWith("rzp_test_") || secret.isBlank()))
            throw new IllegalStateException("Razorpay checkout requires test-mode credentials; live keys are not accepted");
        this.keyId=keyId; this.webhookSecret=webhookSecret; this.enabled=enabled;
        var factory=new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(15));
        http=RestClient.builder().baseUrl("https://api.razorpay.com/v1").requestFactory(factory)
                .defaultHeaders(headers->headers.setBasicAuth(keyId,secret)).build();
    }
    public boolean enabled() { return enabled; }
    public String keyId() { return keyId; }
    public void requireEnabled() {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Razorpay test payments are not configured");
    }
    private JsonNode required(JsonNode value) {
        if (value == null) throw new IllegalStateException("Missing Razorpay response");
        return value;
    }
    public JsonNode findOrder(UUID receipt) {
        requireEnabled();
        JsonNode result=required(http.get().uri("/orders?receipt={receipt}&count=100",receipt).retrieve().body(JsonNode.class));
        JsonNode found=null;
        if (!result.path("items").isArray()) throw new IllegalStateException("Invalid Razorpay order list");
        for (JsonNode order : result.path("items")) if (receipt.toString().equals(order.path("receipt").asText())) {
            if (found != null) throw new IllegalStateException("Duplicate Razorpay receipt; reconciliation is required");
            found=order;
        }
        return found;
    }
    public JsonNode createOrder(UUID receipt,BigDecimal amount) {
        requireEnabled();
        return required(http.post().uri("/orders").body(Map.of("amount",amount.movePointRight(2).longValueExact(),
                "currency","INR","receipt",receipt.toString())).retrieve().body(JsonNode.class));
    }
    public JsonNode payments(String order) {
        requireEnabled();
        JsonNode result=required(http.get().uri("/orders/{id}/payments",order).retrieve().body(JsonNode.class));
        if (!result.path("items").isArray()) throw new IllegalStateException("Invalid Razorpay payment list");
        return result.path("items");
    }
    public JsonNode refund(String payment,UUID id,BigDecimal amount) {
        requireEnabled();
        return required(http.post().uri("/payments/{id}/refund",payment)
                .header("X-Refund-Idempotency",id.toString())
                .body(Map.of("amount",amount.movePointRight(2).longValueExact(),"speed","normal","receipt",id.toString()))
                .retrieve().body(JsonNode.class));
    }
    public JsonNode capture(String payment,BigDecimal amount) {
        requireEnabled();
        return required(http.post().uri("/payments/{id}/capture",payment)
                .body(Map.of("amount",amount.movePointRight(2).longValueExact(),"currency","INR")).retrieve().body(JsonNode.class));
    }
    public JsonNode fetchRefund(String id) {
        requireEnabled();
        return required(http.get().uri("/refunds/{id}",id).retrieve().body(JsonNode.class));
    }
    public void verifyWebhook(String body,String signature) {
        requireEnabled();
        if (webhookSecret.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Razorpay webhook secret is not configured");
        if (signature == null || !signature.matches("[0-9a-fA-F]{64}"))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid webhook signature");
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            if (!MessageDigest.isEqual(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)),HexFormat.of().parseHex(signature)))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid webhook signature");
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Webhook signature verification unavailable",e); }
    }
}
