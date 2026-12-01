package com.example.distrobackend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record UpdateMyProfileRequest(
        @NotBlank @Size(max = 150) String fullName,
        @Size(max = 150) String email,
        @NotBlank String phoneNumber,
        @Size(max = 80) String shopName
) { }
