package com.example.distrobackend.configuration;

import com.example.distrobackend.service.TripService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Emails one replacement delivery code when an operator sets the stop id.
 * The value must be cleared after that start so a later restart does not
 * retire the code that was just sent.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeliveryCodeResendRunner implements ApplicationRunner {

    private final TripService tripService;

    @Value("${app.delivery.resend-stop-id:}")
    private String stopId;

    @Override
    public void run(ApplicationArguments args) {
        if (stopId == null || stopId.isBlank()) {
            return;
        }
        String requested = stopId.trim();
        try {
            tripService.reissueDeliveryCode(UUID.fromString(requested));
            log.info("Reissued the delivery code for stop {}", requested);
        } catch (RuntimeException ex) {
            log.error("Could not reissue the delivery code for stop {}", requested, ex);
        }
    }
}
