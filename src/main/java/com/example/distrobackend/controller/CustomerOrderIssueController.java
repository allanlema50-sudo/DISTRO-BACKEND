package com.example.distrobackend.controller;

import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.service.CustomerOrderReconciliationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/orders", "/api/orders"})
public class CustomerOrderIssueController {
    private final CustomerOrderReconciliationService reconciliationService;

    public CustomerOrderIssueController(CustomerOrderReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/{orderId}/issues")
    @ResponseStatus(HttpStatus.CREATED)
    public void report(@AuthenticationPrincipal AuthenticatedUser actor,
                       @PathVariable UUID orderId,
                       @Valid @RequestBody ReportCustomerOrderIssueRequest request) {
        reconciliationService.reportIssue(actor, orderId, request.reason(), request.note());
    }

    public record ReportCustomerOrderIssueRequest(
            @NotBlank @Size(max = 40) String reason,
            @Size(max = 500) String note
    ) {}
}
