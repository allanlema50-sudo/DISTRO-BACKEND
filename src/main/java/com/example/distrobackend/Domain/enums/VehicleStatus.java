package com.example.distrobackend.Domain.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Locale;

public enum VehicleStatus {
    ACTIVE,
    INACTIVE,
    MAINTENANCE;

    @JsonCreator
    public static VehicleStatus fromJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ACTIVE", "AVAILABLE", "READY", "IDLE" -> ACTIVE;
            case "MAINTENANCE" -> MAINTENANCE;
            case "INACTIVE", "OUT_OF_SERVICE" -> INACTIVE;
            default -> throw new IllegalArgumentException("Unsupported vehicle status: " + raw);
        };
    }
}
