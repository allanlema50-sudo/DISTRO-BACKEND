package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.OtpPurpose;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@Profile("prod")
@ConditionalOnProperty(prefix = "otp", name = "provider", havingValue = "resend")
public class ResendOtpSender implements OtpSender {

    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${resend.api.key}")
    private String resendApiKey;

    @Value("${resend.from.email:onboarding@resend.dev}")
    private String fromEmail;

    @Override
    public void send(User user, OtpPurpose purpose, String code, long ttlMinutes) {
        send(user, purpose, code, ttlMinutes, null);
    }

    @Override
    public void send(User user, OtpPurpose purpose, String code, long ttlMinutes, String reference) {
        send(user, purpose, code, ttlMinutes, reference, null);
    }

    @Override
    public void send(User user, OtpPurpose purpose, String code, long ttlMinutes, String reference,
                     String instruction) {
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            sendViaEmail(user.getEmail(), purpose, code, ttlMinutes, reference, instruction);
        }
        else {
            throw new ApiException(ErrorCode.INTERNAL_ERROR,
                    "OTP delivery is not configured for users without an email address");
        }
    }

    private void sendViaEmail(String email, OtpPurpose purpose, String code, long ttlMinutes, String reference,
                               String instruction) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(resendApiKey);

            Map<String, Object> body = new HashMap<>();
            body.put("from", "Distro <" + fromEmail + ">");
            body.put("to", List.of(email));
            body.put("subject", "Your Distro Verification Code");
            String about = reference == null || reference.isBlank() ? "" : " for " + reference.trim();
            boolean delivery = purpose == OtpPurpose.DELIVERY_CONFIRMATION;
            String detail = delivery
                    ? (instruction == null || instruction.isBlank()
                    ? "Give this code to the driver to complete the delivery."
                    : instruction.trim())
                    : "This code expires in " + ttlMinutes + " minutes.";
            String lifetime = delivery
                    ? "<p>This delivery code stays valid until the delivery is confirmed.</p>"
                    : "<p>This code expires in " + ttlMinutes + " minutes.</p>";
            body.put("html", "<h2>Distro Verification</h2><p>Your " + purpose + " code" + about
                    + " is: <strong>" + code + "</strong></p><p>" + detail + "</p>" + lifetime);

            HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);
            restTemplate.postForObject("https://api.resend.com/emails", request, String.class);
            log.info("Successfully sent OTP email via Resend to {}", email);
        } catch (Exception e) {
            log.error("Failed to send OTP email to {}", email, e);
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "OTP provider unavailable");
        }
    }
}
