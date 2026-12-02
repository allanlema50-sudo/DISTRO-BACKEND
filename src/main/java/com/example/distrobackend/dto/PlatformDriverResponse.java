package com.example.distrobackend.dto;

import java.util.UUID;

public record PlatformDriverResponse(
        UUID id,
        String fullName,
        String phoneNumber
) {
}
