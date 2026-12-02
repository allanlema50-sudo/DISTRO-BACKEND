package com.example.distrobackend.controller;

import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.DriverRegistrationRequest;
import com.example.distrobackend.dto.DriverOperationalStatusRequest;
import com.example.distrobackend.dto.DriverLocationRequest;
import com.example.distrobackend.dto.DriverResponse;
import com.example.distrobackend.dto.PlatformDriverResponse;
import com.example.distrobackend.dto.DriverSelfProfileResponse;
import com.example.distrobackend.dto.UpdateDriverAvailabilityRequest;
import com.example.distrobackend.dto.UpdateDriverRequest;
import com.example.distrobackend.dto.UpdateUserStatusRequest;
import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.service.DriverService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.MediaType;
import com.example.distrobackend.dto.UserResponse;
import com.example.distrobackend.service.UserService;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/drivers")
@RequiredArgsConstructor
public class DriverController {

    private final DriverService driverService;
    private final UserService userService;

    @PostMapping
    public org.springframework.http.ResponseEntity<?> registerOrInvite(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody DriverRegistrationRequest request) {
        if (actor != null && (actor.role() == UserRole.MANUFACTURER_ADMIN
                || actor.role() == UserRole.DISTRIBUTOR_ADMIN)) {
            DriverResponse driver = driverService.registerForOrganization(actor, request);
            return org.springframework.http.ResponseEntity.status(org.springframework.http.HttpStatus.CREATED)
                    .body(driver);
        }
        DriverResponse driver = driverService.registerForReview(actor, request);
        return org.springframework.http.ResponseEntity.status(org.springframework.http.HttpStatus.CREATED).body(driver);
    }

    @GetMapping
    public Page<DriverResponse> list(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String availability,
            @RequestParam(required = false) UUID organizationId,
            Pageable pageable) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) requireOrganizationRole(actor, false);
        DriverStatusFilter statusFilter = parseStatus(status);
        return driverService.list(actor, organizationId, statusFilter.userStatus(),
                statusFilter.approvalStatus(), parseAvailability(availability), pageable);
    }

    @GetMapping("/platform")
    public List<PlatformDriverResponse> platformDrivers(@AuthenticationPrincipal AuthenticatedUser actor) {
        return driverService.listPlatformDrivers(actor);
    }

    @PostMapping(value = "/{driverId}/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public UserResponse uploadAvatar(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId,
            @RequestPart("avatar") MultipartFile avatar) {
        return userService.uploadDriverAvatar(actor, driverId, avatar);
    }

    @GetMapping("/{driverId}")
    public DriverResponse get(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) requireOrganizationRole(actor, true);
        return driverService.get(actor, driverId);
    }

    @GetMapping("/me")
    public DriverSelfProfileResponse getMyProfile(@AuthenticationPrincipal AuthenticatedUser actor) {
        return driverService.getMyProfile(actor);
    }

    @PatchMapping("/{driverId}")
    public DriverResponse update(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId,
            @Valid @RequestBody UpdateDriverRequest request) {
        if (actor == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        if (actor.role() == UserRole.DRIVER && !actor.userId().equals(driverId)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "A driver cannot update another driver's profile");
        }
        if (actor.role() != UserRole.DRIVER
                && actor.role() != UserRole.MANUFACTURER_ADMIN
                && actor.role() != UserRole.DISTRIBUTOR_ADMIN
                && actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return driverService.update(actor, driverId, request);
    }

    @PatchMapping("/{driverId}/status")
    public DriverResponse updateStatus(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId,
            @Valid @RequestBody UpdateUserStatusRequest request) {
        if (actor == null || (actor.role() != UserRole.SUPER_ADMIN
                && actor.role() != UserRole.MANUFACTURER_ADMIN
                && actor.role() != UserRole.DISTRIBUTOR_ADMIN)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return driverService.updateStatus(actor, driverId, request);
    }

    @PatchMapping("/{driverId}/availability")
    public DriverResponse updateAvailability(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId,
            @Valid @RequestBody UpdateDriverAvailabilityRequest request) {
        return driverService.updateAvailability(actor, driverId, request);
    }

    @PatchMapping("/{driverId}/operational-status")
    public DriverResponse updateOperationalStatus(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID driverId,
            @Valid @RequestBody DriverOperationalStatusRequest request) {
        String status = request.status().trim().toUpperCase(java.util.Locale.ROOT);
        boolean available = switch (status) {
            case "AVAILABLE" -> true;
            case "OFF_DUTY", "UNAVAILABLE" -> false;
            default -> throw new ApiException(ErrorCode.BAD_REQUEST,
                    "status must be AVAILABLE or OFF_DUTY");
        };
        return driverService.updateAvailability(actor, driverId,
                new UpdateDriverAvailabilityRequest(available));
    }

    @PostMapping("/me/location")
    public DriverResponse recordLocation(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody DriverLocationRequest request) {
        return driverService.recordLocation(actor, request);
    }

    private static void requireOrganizationRole(AuthenticatedUser actor, boolean allowDriver) {
        if (actor == null) throw new ApiException(ErrorCode.ACCESS_DENIED);
        if (actor.role() == UserRole.DRIVER) {
            if (allowDriver) return;
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        if (actor.organizationId() == null
                || (actor.role() != UserRole.MANUFACTURER_ADMIN
                && actor.role() != UserRole.MANUFACTURER_STAFF
                && actor.role() != UserRole.DISTRIBUTOR_ADMIN
                && actor.role() != UserRole.DISTRIBUTOR_STAFF)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    private static void requireOrganizationAdmin(AuthenticatedUser actor) {
        if (actor == null || (actor.role() != UserRole.MANUFACTURER_ADMIN
                && actor.role() != UserRole.DISTRIBUTOR_ADMIN)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    private static DriverStatusFilter parseStatus(String status) {
        if (status == null || status.isBlank()) return new DriverStatusFilter(null, null);
        if ("APPROVED".equalsIgnoreCase(status)) {
            return new DriverStatusFilter(null, DriverApprovalStatus.APPROVED);
        }
        if ("PENDING_REVIEW".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status)) {
            return new DriverStatusFilter(null, DriverApprovalStatus.valueOf(status.trim().toUpperCase(java.util.Locale.ROOT)));
        }
        try {
            return new DriverStatusFilter(
                    UserStatus.valueOf(status.trim().toUpperCase(java.util.Locale.ROOT)), null);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Invalid driver status");
        }
    }

    private static Boolean parseAvailability(String availability) {
        if (availability == null || availability.isBlank()) return null;
        return switch (availability.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "AVAILABLE" -> true;
            case "UNAVAILABLE" -> false;
            default -> throw new ApiException(ErrorCode.BAD_REQUEST,
                    "availability must be AVAILABLE or UNAVAILABLE");
        };
    }

    private record DriverStatusFilter(UserStatus userStatus, DriverApprovalStatus approvalStatus) {}
}
