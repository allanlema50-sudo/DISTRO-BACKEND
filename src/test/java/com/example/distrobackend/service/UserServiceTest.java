package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.Invitation;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.RiderProfile;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.InvitationStatus;
import com.example.distrobackend.Domain.enums.Organizationtype;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.dto.UpdateMyProfileRequest;
import com.example.distrobackend.dto.UpdateUserStatusRequest;
import com.example.distrobackend.repository.InvitationRepository;
import com.example.distrobackend.repository.RiderProfileRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.repository.OtpVerificationRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private OtpVerificationRepository otpRepository;
    @Mock private RefreshTokenService refreshTokenService;

    private UserService userService;
    private UUID organizationId;

    @BeforeEach
    void setUp() {
        userService = new UserService(userRepository, otpRepository, refreshTokenService);
        organizationId = UUID.randomUUID();
    }

    @Test
    void organizationAdminCannotSuspendTheirOwnAccount() {
        UUID adminId = UUID.randomUUID();
        AuthenticatedUser actor = principal(adminId, UserRole.MANUFACTURER_ADMIN);

        assertThatThrownBy(() -> userService.updateStatusForOrganization(
                actor, adminId, new UpdateUserStatusRequest(UserStatus.SUSPENDED)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("own account");

        verify(userRepository, never()).findOrganizationAdministratorsForUpdate(any(), any());
    }

    @Test
    void organizationAdminCannotDisableTheLastActiveOrganizationAdministrator() {
        UUID targetId = UUID.randomUUID();
        User target = organizationUser(targetId, UserRole.MANUFACTURER_ADMIN, UserStatus.ACTIVE);
        when(userRepository.findOrganizationAdministratorsForUpdate(any(), any()))
                .thenReturn(List.of(target));
        when(userRepository.findByIdForUpdate(targetId)).thenReturn(Optional.of(target));

        assertThatThrownBy(() -> userService.updateStatusForOrganization(
                principal(UUID.randomUUID(), UserRole.MANUFACTURER_ADMIN),
                targetId, new UpdateUserStatusRequest(UserStatus.DEACTIVATED)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("at least one active administrator");

        verify(refreshTokenService, never()).revokeAll(targetId);
    }

    @Test
    void organizationAdminCannotManageAMemberFromAnotherOrganization() {
        UUID targetId = UUID.randomUUID();
        Organization otherOrganization = organization(UUID.randomUUID(), Organizationtype.MANUFACTURER);
        User target = organizationUser(targetId, UserRole.MANUFACTURER_STAFF, UserStatus.ACTIVE);
        target.setOrganization(otherOrganization);
        when(userRepository.findOrganizationAdministratorsForUpdate(any(), any())).thenReturn(List.of());
        when(userRepository.findByIdForUpdate(targetId)).thenReturn(Optional.of(target));

        assertThatThrownBy(() -> userService.updateStatusForOrganization(
                principal(UUID.randomUUID(), UserRole.MANUFACTURER_ADMIN),
                targetId, new UpdateUserStatusRequest(UserStatus.SUSPENDED)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("permission");

        verify(refreshTokenService, never()).revokeAll(targetId);
    }

    @Test
    void changingEmailUpdatesTheAccountAndPendingInvitations() {
        UUID userId = UUID.randomUUID();
        User user = customer(userId, "old@example.com", "+254711223344");
        Invitation invitation = new Invitation();
        invitation.setEmail("old@example.com");
        invitation.setStatus(InvitationStatus.PENDING);
        InvitationRepository invitations = org.mockito.Mockito.mock(InvitationRepository.class);
        ReflectionTestUtils.setField(userService, "invitationRepository", invitations);
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailIgnoreCase("new@example.com")).thenReturn(Optional.empty());
        when(invitations.findByInvitedUser_Id(userId)).thenReturn(List.of(invitation));
        when(invitations.findByEmailIgnoreCaseAndStatus("old@example.com", InvitationStatus.PENDING))
                .thenReturn(List.of(invitation));

        var saved = userService.updateMyProfile(userId, new UpdateMyProfileRequest(
                "Harry Edward", "New@Example.com", "0711223344", "Wa John main hardware"));

        assertThat(saved.email()).isEqualTo("new@example.com");
        assertThat(saved.fullName()).isEqualTo("Harry Edward");
        assertThat(saved.phoneNumber()).isEqualTo("+254711223344");
        assertThat(invitation.getEmail()).isEqualTo("new@example.com");
        assertThat(invitation.getFullName()).isEqualTo("Harry Edward");
    }

    @Test
    void driverNameWaitsForApprovalWhileEmailIsSaved() {
        UUID userId = UUID.randomUUID();
        User user = customer(userId, "driver@example.com", "+254700000111");
        user.setRole(UserRole.DRIVER);
        user.setFullName("Alex Mwangi");
        RiderProfile profile = new RiderProfile();
        profile.setUser(user);
        RiderProfileRepository profiles = org.mockito.Mockito.mock(RiderProfileRepository.class);
        ReflectionTestUtils.setField(userService, "riderProfileRepository", profiles);
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailIgnoreCase("new-driver@example.com")).thenReturn(Optional.empty());
        when(profiles.findById(userId)).thenReturn(Optional.of(profile));

        var saved = userService.updateMyProfile(userId, new UpdateMyProfileRequest(
                "Alex Kariuki", "new-driver@example.com", "+254700000111", null));

        assertThat(saved.email()).isEqualTo("new-driver@example.com");
        assertThat(saved.fullName()).isEqualTo("Alex Mwangi");
        assertThat(profile.getPendingFullName()).isEqualTo("Alex Kariuki");
        assertThat(profile.getPendingPhoneNumber()).isNull();
    }

    private User customer(UUID id, String email, String phone) {
        User user = new User();
        user.setId(id);
        user.setRole(UserRole.CUSTOMER);
        user.setStatus(UserStatus.ACTIVE);
        user.setFullName("Harry");
        user.setEmail(email);
        user.setPhoneNumber(phone);
        user.setPhoneVerified(true);
        return user;
    }

    private AuthenticatedUser principal(UUID userId, UserRole role) {
        return new AuthenticatedUser(userId, role, organizationId,
                Organizationtype.MANUFACTURER, Instant.now().plusSeconds(300));
    }

    private User organizationUser(UUID id, UserRole role, UserStatus status) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setStatus(status);
        user.setOrganization(organization(organizationId, Organizationtype.MANUFACTURER));
        return user;
    }

    private Organization organization(UUID id, Organizationtype type) {
        Organization organization = new Organization();
        organization.setId(id);
        organization.setType(type);
        return organization;
    }
}
