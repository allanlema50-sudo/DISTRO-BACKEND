package com.example.distrobackend.controller.admin;

import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.service.CustomerOrderReconciliationService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/customer-order-reconciliation")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class AdminCustomerOrderReconciliationController {
    private final CustomerOrderReconciliationService reconciliationService;

    public AdminCustomerOrderReconciliationController(CustomerOrderReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @GetMapping
    public CustomerOrderReconciliationService.CustomerOrderReconciliationSummary summary(
            @AuthenticationPrincipal AuthenticatedUser actor) {
        return reconciliationService.summary(actor);
    }

    @PostMapping("/{orderId}/release")
    public void release(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable UUID orderId) {
        reconciliationService.releaseHold(actor, orderId);
    }

    @PostMapping("/{orderId}/refund")
    public void refund(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable UUID orderId) {
        reconciliationService.refundHold(actor, orderId);
    }
}
