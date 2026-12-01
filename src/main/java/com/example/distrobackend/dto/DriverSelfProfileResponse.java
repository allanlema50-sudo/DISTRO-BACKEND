package com.example.distrobackend.dto;

import com.example.distrobackend.Domain.entity.RiderProfile;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import com.example.distrobackend.Domain.enums.UserStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

public record DriverSelfProfileResponse(UUID id, String fullName, String phoneNumber, String email,
                                        UserStatus status, DriverApprovalStatus approvalStatus,
                                        boolean available, Double currentLat, Double currentLng,
                                        OffsetDateTime lastLocationAt,
                                        String pendingFullName, String pendingPhoneNumber,
                                        String pendingLicenseNumber,
                                        String vehicleRegistration, String vehicleMake, String vehicleModel,
                                        String vehicleType, String vehicleImageUrl, String avatarUrl) {
    public static DriverSelfProfileResponse from(User user, RiderProfile profile) {
        return from(user, profile, null);
    }

    public static DriverSelfProfileResponse from(User user, RiderProfile profile,
                                                 com.example.distrobackend.Domain.entity.Vehicle vehicle) {
        return new DriverSelfProfileResponse(user.getId(), user.getFullName(), user.getPhoneNumber(),
                user.getEmail(), user.getStatus(), user.getDriverApprovalStatus(),
                profile != null && profile.isAvailable(), profile == null ? null : profile.getCurrentLat(),
                profile == null ? null : profile.getCurrentLng(), profile == null ? null : profile.getLastLocationAt(),
                profile == null ? null : profile.getPendingFullName(),
                profile == null ? null : profile.getPendingPhoneNumber(),
                profile == null ? null : profile.getPendingLicenseNumber(),
                vehicle == null ? null : vehicle.getRegistrationNumber(),
                vehicle == null ? null : vehicle.getMake(),
                vehicle == null ? null : vehicle.getModel(),
                vehicle == null ? null : vehicle.getVehicleType(),
                vehicle != null && vehicle.isImageAvailable()
                        ? "/api/v1/vehicles/" + vehicle.getId() + "/image" : null,
                user.isAvatarAvailable() ? "/api/users/" + user.getId() + "/avatar" : null);
    }
}
