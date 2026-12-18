package dev.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class Razorpay {
    private final RestClient client;
    private final String key;
    private final String secret;

    Razorpay(RestClient.Builder builder, @Value("${RAZORPAY_KEY_ID:}") String key,
             @Value("${RAZORPAY_KEY_SECRET:}") String secret) {
        this.key = key;
        this.secret = secret;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(6));
        client = builder.baseUrl("https://api.razorpay.com/v1").requestFactory(factory)
                .defaultHeaders(h -> { if (enabled()) h.setBasicAuth(key, secret); }).build();
    }

    boolean enabled() {
        return key.matches("rzp_test_[a-zA-Z0-9]+") && !secret.isBlank();
    }

    String publicKey() { return enabled() ? key : null; }

    String create(UUID id, long amount) {
        if (!enabled()) throw new IllegalStateException();
        var result = client.post().uri("/orders").body(Map.of("amount",amount,"currency","INR",
                "receipt",id.toString())).retrieve().body(JsonNode.class);
        if (result == null || !result.path("id").asText().matches("order_[a-zA-Z0-9]+")
                || result.path("amount").asLong() != amount || !"INR".equals(result.path("currency").asText()))
            throw new IllegalStateException();
        return result.get("id").asText();
    }

    boolean verify(String order, String payment, String signature) {
        if (!enabled()) return false;
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal((order+"|"+payment).getBytes(StandardCharsets.UTF_8)),
                    HexFormat.of().parseHex(signature));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return false;
        }
    }

    JsonNode payments(String order) {
        if (!enabled()) throw new IllegalStateException();
        var response = client.get().uri("/orders/{id}/payments",order).retrieve().body(JsonNode.class);
        if (response == null || !response.path("items").isArray()) throw new IllegalStateException();
        return response.get("items");
    }
}