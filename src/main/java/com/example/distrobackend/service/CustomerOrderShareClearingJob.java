package com.example.distrobackend.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

@Component
public class CustomerOrderShareClearingJob {
    private final CustomerOrderReconciliationService reconciliationService;

    public CustomerOrderShareClearingJob(CustomerOrderReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(fixedDelayString = "${customer.order.share-clear-ms:60000}")
    public void clearDueShares() {
        reconciliationService.clearDueShares(OffsetDateTime.now());
    }
}
