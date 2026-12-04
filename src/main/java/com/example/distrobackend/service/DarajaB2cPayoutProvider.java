package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Daraja B2C v3 adapter. A successful HTTP acknowledgement is not payout completion. */
@Service
public class DarajaB2cPayoutProvider {
    private final RestTemplate restTemplate;
    private final MpesaCallbackGuard callbackGuard;

    @Value("${mpesa.b2c.enabled:false}") private boolean enabled;
    @Value("${mpesa.b2c.url:${mpesa.base-url}/mpesa/b2c/v3/paymentrequest}") private String payoutUrl;
    @Value("${mpesa.auth-url}") private String authUrl;
    @Value("${mpesa.consumer-key:}") private String consumerKey;
    @Value("${mpesa.consumer-secret:}") private String consumerSecret;
    @Value("${mpesa.b2c.initiator-name:}") private String initiatorName;
    @Value("${mpesa.b2c.security-credential:}") private String securityCredential;
    @Value("${mpesa.b2c.shortcode:}") private String shortcode;
    @Value("${mpesa.b2c.result-url:}") private String resultUrl;
    @Value("${mpesa.b2c.timeout-url:}") private String timeoutUrl;
    @Value("${mpesa.mode:TEST}") private String providerMode;

    public DarajaB2cPayoutProvider(@Qualifier("darajaRestTemplate") RestTemplate restTemplate,
                                   MpesaCallbackGuard callbackGuard) {
        this.restTemplate = restTemplate;
        this.callbackGuard = callbackGuard;
    }

    public boolean enabled() { return enabled; }

    public String mode() { return "LIVE".equalsIgnoreCase(providerMode) ? "LIVE" : "TEST"; }

    public Ack pay(String reference, BigDecimal amount, String currency, String phone, String remarks) {
        requireConfigured();
        if (!"KES".equalsIgnoreCase(currency) || amount == null || amount.signum() <= 0
                || amount.stripTrailingZeros().scale() > 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Daraja B2C requires a positive whole-KES amount");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("OriginatorConversationID", reference);
        body.put("InitiatorName", initiatorName.trim());
        body.put("SecurityCredential", securityCredential.trim());
        body.put("CommandID", "BusinessPayment");
        body.put("Amount", amount.longValueExact());
        body.put("PartyA", shortcode.trim());
        body.put("PartyB", phone);
        body.put("Remarks", safeRemarks(remarks));
        body.put("QueueTimeOutURL", callbackGuard.callbackUrlWithToken(timeoutUrl));
        body.put("ResultURL", callbackGuard.callbackUrlWithToken(resultUrl));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            ResponseEntity<JsonNode> response = restTemplate.postForEntity(payoutUrl,
                    new HttpEntity<>(body, headers), JsonNode.class);
            JsonNode root = response.getBody();
            if (root == null || !"0".equals(textOrDefault(root.path("ResponseCode"), ""))) {
                throw new DarajaOutcomeUnknownException("Daraja returned an incomplete B2C acknowledgement");
            }
            String originatorId = textOrDefault(root.path("OriginatorConversationID"), "");
            if (!reference.equals(originatorId)) {
                throw new DarajaOutcomeUnknownException("Daraja returned a mismatched B2C reference");
            }
            return new Ack(originatorId, nullableText(root.path("ConversationID")),
                    textOrDefault(root.path("ResponseDescription"), "Request accepted"));
        } catch (HttpStatusCodeException ex) {
            if (ex.getStatusCode().is5xxServerError()) {
                throw new DarajaOutcomeUnknownException("Daraja B2C outcome is unknown", ex);
            }
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Daraja rejected the B2C payout request");
        } catch (ResourceAccessException ex) {
            throw new DarajaOutcomeUnknownException("Daraja B2C outcome is unknown", ex);
        } catch (RestClientException ex) {
            throw new DarajaOutcomeUnknownException("Daraja B2C outcome is unknown", ex);
        }
    }

    private String accessToken() {
        String basic = Base64.getEncoder().encodeToString(
                (consumerKey + ":" + consumerSecret).getBytes(StandardCharsets.UTF_8));
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Basic " + basic);
        try {
            ResponseEntity<JsonNode> response = restTemplate.exchange(authUrl, HttpMethod.GET,
                    new HttpEntity<>(headers), JsonNode.class);
            String token = response.getBody() == null ? null
                    : nullableText(response.getBody().path("access_token"));
            if (token == null || token.isBlank()) {
                throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                        "Daraja authentication response was incomplete");
            }
            return token;
        } catch (HttpStatusCodeException ex) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Daraja authentication was rejected; verify the OAuth credentials and environment");
        } catch (RestClientException ex) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Daraja authentication could not be completed before the payout request");
        }
    }

    private void requireConfigured() {
        if (!enabled || isBlank(consumerKey) || isBlank(consumerSecret) || isBlank(initiatorName)
                || isBlank(securityCredential) || isBlank(shortcode) || isBlank(resultUrl)
                || isBlank(timeoutUrl) || !isHttps(payoutUrl) || !isHttps(authUrl)) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Daraja B2C is disabled or its credentials/callback URLs are incomplete");
        }
        String requiredHost = "LIVE".equals(mode()) ? "api.safaricom.co.ke" : "sandbox.safaricom.co.ke";
        if (!requiredHost.equalsIgnoreCase(URI.create(payoutUrl).getHost())
                || !requiredHost.equalsIgnoreCase(URI.create(authUrl).getHost())) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "MPESA_MODE must match the Daraja B2C and OAuth endpoint environment");
        }
    }

    private static String safeRemarks(String value) {
        String cleaned = value == null ? "LogiFlow supplier settlement" : value.replaceAll("[^A-Za-z0-9 ._-]", " ").trim();
        if (cleaned.length() < 2) cleaned = "LogiFlow supplier settlement";
        return cleaned.substring(0, Math.min(cleaned.length(), 100));
    }

    private static boolean isBlank(String value) { return value == null || value.isBlank(); }

    private static boolean isHttps(String value) {
        try {
            return "https".equalsIgnoreCase(URI.create(value).getScheme());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String textOrDefault(JsonNode node, String fallback) {
        String value = nullableText(node);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String nullableText(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asString();
    }

    public record Ack(String originatorConversationId, String conversationId, String description) {}

    public static class DarajaOutcomeUnknownException extends RuntimeException {
        public DarajaOutcomeUnknownException(String message) { super(message); }
        public DarajaOutcomeUnknownException(String message, Throwable cause) { super(message, cause); }
    }
}
