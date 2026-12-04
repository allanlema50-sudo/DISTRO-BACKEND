package com.example.distrobackend.dto;

import java.util.UUID;

public record PurchaseOrderTracking(
        UUID shipmentId,
        String shipmentStatus,
        UUID tripId,
        String tripNumber,
        String tripStatus,
        String driverName,
        String vehicleRegistration,
        String originName,
        String originAddress,
        Double originLatitude,
        Double originLongitude,
        String destinationName,
        String destinationAddress,
        Double destinationLatitude,
        Double destinationLongitude
) {}
