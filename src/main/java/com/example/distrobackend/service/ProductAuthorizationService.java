package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.DistributorProductAuthorization;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.StockItem;
import com.example.distrobackend.Domain.enums.Organizationtype;
import com.example.distrobackend.Domain.enums.NotificationPriority;
import com.example.distrobackend.Domain.enums.NotificationType;
import com.example.distrobackend.Domain.enums.ProductAuthorizationStatus;
import com.example.distrobackend.Domain.enums.ProductPublicationStatus;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.Exception.ResourceNotFoundException;
import com.example.distrobackend.dto.CreateProductAuthorizationRequest;
import com.example.distrobackend.dto.ProductAuthorizationDecisionRequest;
import com.example.distrobackend.dto.ProductAuthorizationResponse;
import com.example.distrobackend.repository.DistributorProductAuthorizationRepository;
import com.example.distrobackend.repository.OrganizationRepository;
import com.example.distrobackend.repository.StockItemRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ProductAuthorizationService {

    private static final int MAX_DECISION_NOTE_LENGTH = 1000;

    private final DistributorProductAuthorizationRepository authorizationRepository;
    private final StockItemRepository stockItemRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final NotificationService notificationService;

    @Transactional(readOnly = true)
    public Page<ProductAuthorizationResponse> list(AuthenticatedUser actor, Pageable pageable) {
        UUID organizationId = requireOrganization(actor, Organizationtype.DISTRIBUTOR);
        return authorizationRepository.findByDistributorOrganization_IdOrderByCreatedAtDesc(organizationId, pageable)
                .map(ProductAuthorizationResponse::from);
    }

    @Transactional(readOnly = true)
    public Page<ProductAuthorizationResponse> listForManufacturer(AuthenticatedUser actor,
                                                                   Pageable pageable) {
        UUID organizationId = requireOrganization(actor, Organizationtype.MANUFACTURER);
        return authorizationRepository.findByManufacturerOrganization_IdOrderByCreatedAtDesc(organizationId, pageable)
                .map(ProductAuthorizationResponse::from);
    }

    @Transactional
    public ProductAuthorizationResponse request(AuthenticatedUser actor,
                                                CreateProductAuthorizationRequest request) {
        Organization distributor = organization(actor, Organizationtype.DISTRIBUTOR);
        StockItem product = stockItemRepository.findById(request.manufacturerProductId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (product.getOrganization() == null
                || product.getOrganization().getType() != Organizationtype.MANUFACTURER
                || product.getSourceStockItem() != null
                || !product.isActive()
                || product.getPublicationStatus() != ProductPublicationStatus.PUBLISHED) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Authorization requests must target a published manufacturer product");
        }
        Organization manufacturer = product.getOrganization();
        Optional<DistributorProductAuthorization> existingAuthorization = authorizationRepository
                .findByProduct_IdAndDistributorOrganization_Id(product.getId(), distributor.getId());
        if (existingAuthorization.isPresent()
                && (existingAuthorization.get().getStatus() == ProductAuthorizationStatus.PENDING
                || existingAuthorization.get().getStatus() == ProductAuthorizationStatus.APPROVED)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "An active authorization request already exists for this product");
        }
        DistributorProductAuthorization authorization = existingAuthorization.orElseGet(
                DistributorProductAuthorization::new);
        authorization.setProduct(product);
        authorization.setManufacturerOrganization(manufacturer);
        authorization.setDistributorOrganization(distributor);
        authorization.setStatus(ProductAuthorizationStatus.PENDING);
        authorization.setRequestNote(request.requestNote() == null ? null : request.requestNote().trim());
        authorization.setTargetMarket(trim(request.targetMarket()));
        authorization.setSalesChannels(trim(request.salesChannels()));
        authorization.setGeographicalCoverage(trim(request.geographicalCoverage()));
        authorization.setDistributionStrategy(trim(request.distributionStrategy()));
        authorization.setAgreedWholesalePrice(null);
        authorization.setMinimumOrderQuantity(null);
        authorization.setDecisionNote(null);
        authorization.setDecidedBy(null);
        authorization.setDecidedAt(null);
        authorization.setRequestedBy(userRepository.getReferenceById(actor.userId()));
        return ProductAuthorizationResponse.from(authorizationRepository.saveAndFlush(authorization));
    }

    @Transactional
    public ProductAuthorizationResponse decide(AuthenticatedUser actor, UUID authorizationId,
                                               ProductAuthorizationDecisionRequest request) {
        UUID manufacturerId = requireOrganization(actor, Organizationtype.MANUFACTURER);
        validateDecisionNote(request.note());
        if (request.status() != ProductAuthorizationStatus.APPROVED
                && request.status() != ProductAuthorizationStatus.REJECTED
                && request.status() != ProductAuthorizationStatus.REVOKED) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Decision must be APPROVED, REJECTED, or REVOKED");
        }
        if (request.status() == ProductAuthorizationStatus.APPROVED
                && ((request.agreedWholesalePrice() == null) != (request.minimumOrderQuantity() == null))) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Wholesale price and minimum order quantity must be supplied together");
        }
        DistributorProductAuthorization authorization = authorizationRepository
                .findByIdAndManufacturerOrganizationForUpdate(authorizationId, manufacturerId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND,
                        "Product authorization not found"));
        ProductAuthorizationStatus current = authorization.getStatus();
        if (current == ProductAuthorizationStatus.REVOKED
                || current == ProductAuthorizationStatus.REJECTED
                || (current == ProductAuthorizationStatus.PENDING
                && request.status() == ProductAuthorizationStatus.REVOKED)
                || (current == ProductAuthorizationStatus.APPROVED
                && request.status() != ProductAuthorizationStatus.REVOKED)) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "The authorization status transition is not allowed");
        }
        authorization.setStatus(request.status());
        authorization.setDecisionNote(request.note() == null ? null : request.note().trim());
        if (request.status() == ProductAuthorizationStatus.APPROVED) {
            authorization.setAgreedWholesalePrice(request.agreedWholesalePrice());
            authorization.setMinimumOrderQuantity(request.minimumOrderQuantity());
        }
        authorization.setDecidedBy(userRepository.getReferenceById(actor.userId()));
        authorization.setDecidedAt(OffsetDateTime.now());
        authorizationRepository.save(authorization);
        String title = request.status() == ProductAuthorizationStatus.APPROVED
                ? "Product authorization approved" : "Product authorization updated";
        String message = request.status() == ProductAuthorizationStatus.APPROVED
                ? "The manufacturer approved your product authorization request. You may now purchase this product directly."
                : "The manufacturer changed your product authorization request to " + request.status() + ".";
        userRepository.findByOrganization_IdAndRole(
                        authorization.getDistributorOrganization().getId(),
                        UserRole.DISTRIBUTOR_ADMIN,
                        org.springframework.data.domain.Pageable.unpaged())
                .forEach(user -> notificationService.create(user, title, message,
                        NotificationType.ORDER, NotificationPriority.HIGH,
                        authorization.getId(), "PRODUCT_AUTHORIZATION"));
        return ProductAuthorizationResponse.from(authorization);
    }

    public boolean isApproved(UUID productId, UUID distributorId) {
        return authorizationRepository.existsByProduct_IdAndDistributorOrganization_IdAndStatus(
                productId, distributorId, ProductAuthorizationStatus.APPROVED);
    }

    public DistributorProductAuthorization requireApprovedPurchase(UUID distributorId, UUID supplierId,
                                                                   StockItem product) {
        if (product == null || product.getOrganization() == null
                || !supplierId.equals(product.getOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "This product belongs to another manufacturer");
        }
        DistributorProductAuthorization authorization = authorizationRepository
                .findByProduct_IdAndDistributorOrganization_Id(product.getId(), distributorId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCESS_DENIED,
                        "This distributor has no authorization request for " + product.getSku()));
        if (authorization.getDistributorOrganization() == null
                || !distributorId.equals(authorization.getDistributorOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "This authorization belongs to another distributor");
        }
        if (authorization.getManufacturerOrganization() == null
                || !supplierId.equals(authorization.getManufacturerOrganization().getId())
                || !supplierId.equals(product.getOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "This authorization belongs to another manufacturer");
        }
        if (authorization.getStatus() == ProductAuthorizationStatus.APPROVED) {
            return authorization;
        }
        if (authorization.getStatus() == ProductAuthorizationStatus.PENDING) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "The authorization request for " + product.getSku() + " is still pending");
        }
        if (authorization.getStatus() == ProductAuthorizationStatus.REJECTED) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "The authorization request for " + product.getSku() + " was rejected");
        }
        if (authorization.getStatus() == ProductAuthorizationStatus.REVOKED) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "The authorization for " + product.getSku() + " was revoked");
        }
        throw new ApiException(ErrorCode.ACCESS_DENIED,
                "The distributor is not authorized to purchase " + product.getSku());
    }

    private static void validateDecisionNote(String note) {
        if (note != null && note.length() > MAX_DECISION_NOTE_LENGTH) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Authorization decision note must not exceed " + MAX_DECISION_NOTE_LENGTH + " characters");
        }
    }

    private static String trim(String value) { return value == null ? null : value.trim(); }

    private Organization organization(AuthenticatedUser actor, Organizationtype type) {
        UUID id = requireOrganization(actor, type);
        return organizationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND,
                        "Organization not found"));
    }

    private static UUID requireOrganization(AuthenticatedUser actor, Organizationtype type) {
        if (actor == null || actor.organizationId() == null || actor.organizationType() != type) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return actor.organizationId();
    }
}
