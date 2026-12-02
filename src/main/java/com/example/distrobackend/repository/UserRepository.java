package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository  extends JpaRepository<User, UUID> {
    Optional<User> findByEmail(String email);
    Optional<User> findByEmailIgnoreCase(String email);
    Optional<User> findByPhoneNumber(String phoneNumber);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u join fetch u.organization "
            + "where u.id = :id and u.organization.id = :organizationId and u.role = :role")
    Optional<User> findOrganizationDriverForUpdate(
            @Param("id") UUID id,
            @Param("organizationId") UUID organizationId,
            @Param("role") UserRole role);
    List<User> findByRole(UserRole role);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") UUID id);
    @EntityGraph(attributePaths = "organization")
    Optional<User> findWithOrganizationById(UUID id);
    @EntityGraph(attributePaths = "organization")
    @Query("select u from User u "
            + "where (:organizationId is null or u.organization.id = :organizationId) "
            + "and (:status is null or u.status = :status) "
            + "and (:role is null or u.role = :role)")
    Page<User> searchForAdministration(
            @Param("organizationId") UUID organizationId,
            @Param("status") com.example.distrobackend.Domain.enums.UserStatus status,
            @Param("role") com.example.distrobackend.Domain.enums.UserRole role,
            Pageable pageable);
    Page<User> findByOrganization_IdAndRole(
            UUID organizationId, UserRole role, Pageable pageable);
    @EntityGraph(attributePaths = "organization")
    Page<User> findByOrganization_Id(UUID organizationId, Pageable pageable);
    @EntityGraph(attributePaths = "organization")
    @Query(value = "select u from User u left join RiderProfile profile on profile.user.id = u.id "
            + "where u.role = :driverRole "
            + "and (:organizationId is null or u.organization.id = :organizationId) "
            + "and (:userStatus is null or u.status = :userStatus) "
            + "and (:approvalStatus is null or u.driverApprovalStatus = :approvalStatus) "
            + "and (:available is null or coalesce(profile.available, false) = :available)",
            countQuery = "select count(u) from User u left join RiderProfile profile on profile.user.id = u.id "
                    + "where u.role = :driverRole "
                    + "and (:organizationId is null or u.organization.id = :organizationId) "
                    + "and (:userStatus is null or u.status = :userStatus) "
                    + "and (:approvalStatus is null or u.driverApprovalStatus = :approvalStatus) "
                    + "and (:available is null or coalesce(profile.available, false) = :available)")
    Page<User> searchDrivers(@Param("organizationId") UUID organizationId,
                             @Param("userStatus") UserStatus userStatus,
                             @Param("approvalStatus") DriverApprovalStatus approvalStatus,
                             @Param("available") Boolean available,
                             @Param("driverRole") UserRole driverRole,
                             Pageable pageable);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.organization.id = :organizationId and u.role in :roles")
    List<User> findOrganizationAdministratorsForUpdate(
            @Param("organizationId") UUID organizationId,
            @Param("roles") Collection<com.example.distrobackend.Domain.enums.UserRole> roles);
    boolean existsByEmail(String email);
    boolean existsByPhoneNumber(String phoneNumber);

    long countByStatus(com.example.distrobackend.Domain.enums.UserStatus status);

    long countByOrganization_Id(UUID organizationId);

    @Query("select count(u) from User u where u.organization.id = :organizationId "
            + "and u.role = com.example.distrobackend.Domain.enums.UserRole.DRIVER "
            + "and u.status = com.example.distrobackend.Domain.enums.UserStatus.ACTIVE "
            + "and u.driverApprovalStatus = com.example.distrobackend.Domain.enums.DriverApprovalStatus.APPROVED")
    long countApprovedDrivers(@Param("organizationId") UUID organizationId);

    @EntityGraph(attributePaths = "organization")
    @Query("select u from User u where u.organization is null "
            + "and u.role = com.example.distrobackend.Domain.enums.UserRole.DRIVER "
            + "and u.status = com.example.distrobackend.Domain.enums.UserStatus.ACTIVE "
            + "and u.driverApprovalStatus = com.example.distrobackend.Domain.enums.DriverApprovalStatus.APPROVED "
            + "order by u.fullName")
    java.util.List<User> findApprovedPlatformDrivers();

    long countByBaseWarehouse_IdAndStatus(
            UUID warehouseId, com.example.distrobackend.Domain.enums.UserStatus status);

    @Query("select u.organization.id, count(u) from User u "
            + "where u.organization.id in :organizationIds group by u.organization.id")
    List<Object[]> countByOrganizationIds(@Param("organizationIds") Collection<UUID> organizationIds);
}
