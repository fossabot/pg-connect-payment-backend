package com.pgconnect.payment.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class RazorpayClientTest {
    @Test
    void liveKeysAreRejectedAndDisabledCheckoutCannotMakePayments() {
        assertThrows(IllegalStateException.class,()->new RazorpayClient("rzp_live_dummy","dummy","dummy",true));
        var disabled=new RazorpayClient("","","",false);
        assertEquals(503,assertThrows(ResponseStatusException.class,disabled::requireEnabled).getStatusCode().value());
    }
    @Test
    void webhookRequiresAnExactSignatureOverTheRawBody() throws Exception {
        var gateway=new RazorpayClient("rzp_test_dummy","dummy","webhook-secret",true);
        String body="{\"event\":\"payment.captured\"}";
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("webhook-secret".getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        String signature=HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        gateway.verifyWebhook(body,signature);
        assertEquals(401,assertThrows(ResponseStatusException.class,()->gateway.verifyWebhook(body+" ",signature)).getStatusCode().value());
        assertThrows(ResponseStatusException.class,()->gateway.verifyWebhook(body,null));
    }
}
