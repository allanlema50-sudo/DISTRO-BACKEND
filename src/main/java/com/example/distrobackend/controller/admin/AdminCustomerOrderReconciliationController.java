package com.example.distrobackend.controller.admin;

import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.service.CustomerOrderReconciliationService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
}
