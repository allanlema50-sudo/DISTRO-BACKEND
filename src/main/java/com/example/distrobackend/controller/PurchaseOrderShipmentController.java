package com.example.distrobackend.controller;

import com.example.distrobackend.dto.ConfirmStopRequest;
import com.example.distrobackend.dto.PurchaseOrderShipmentResponse;
import com.example.distrobackend.dto.ReceiveShipmentRequest;
import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.service.PurchaseOrderShipmentService;
import com.example.distrobackend.service.TripService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/purchase-order-shipments")
@PreAuthorize("hasAnyRole('DISTRIBUTOR_ADMIN','DISTRIBUTOR_STAFF')")
@RequiredArgsConstructor
public class PurchaseOrderShipmentController {

    private final PurchaseOrderShipmentService shipmentService;
    private final TripService tripService;

    @GetMapping
    public Page<PurchaseOrderShipmentResponse> list(@AuthenticationPrincipal AuthenticatedUser actor,
                                      @PageableDefault(size = 20) Pageable pageable) {
        return shipmentService.listForDistributor(actor, pageable);
    }

    @GetMapping("/{shipmentId}")
    public PurchaseOrderShipmentResponse get(@AuthenticationPrincipal AuthenticatedUser actor,
                                @PathVariable UUID shipmentId) {
        return shipmentService.get(actor, shipmentId);
    }

    @PostMapping("/{shipmentId}/receive")
    public PurchaseOrderShipmentResponse receive(@AuthenticationPrincipal AuthenticatedUser actor,
                                    @PathVariable UUID shipmentId,
                                    @Valid @RequestBody(required = false) ReceiveShipmentRequest request) {
        return shipmentService.receive(actor, shipmentId, request);
    }

    @PostMapping("/{shipmentId}/delivery-code")
    public PurchaseOrderShipmentResponse confirmDeliveryCode(@AuthenticationPrincipal AuthenticatedUser actor,
                                                             @PathVariable UUID shipmentId,
                                                             @Valid @RequestBody ConfirmStopRequest request) {
        return tripService.confirmDistributorDeliveryCode(actor, shipmentId, request.otp());
    }
}
