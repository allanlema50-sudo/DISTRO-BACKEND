package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.RestockRequest;
import com.example.distrobackend.Domain.entity.StockItem;
import com.example.distrobackend.Domain.entity.StockMovement;
import com.example.distrobackend.Domain.entity.Warehouse;
import com.example.distrobackend.Domain.enums.StockMovementType;
import com.example.distrobackend.Domain.enums.Organizationtype;
import com.example.distrobackend.Domain.enums.ProductPublicationStatus;
import com.example.distrobackend.Domain.enums.RestockRequestStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.Exception.InsufficientStockException;
import com.example.distrobackend.Exception.ResourceNotFoundException;
import com.example.distrobackend.dto.CreateStockItemRequest;
import com.example.distrobackend.dto.ProductResponse;
import com.example.distrobackend.dto.StockAdjustmentRequest;
import com.example.distrobackend.dto.CreateStockIntakeRequest;
import com.example.distrobackend.dto.StockIntakeResponse;
import com.example.distrobackend.dto.StockItemResponse;
import com.example.distrobackend.dto.StockMovementResponse;
import com.example.distrobackend.dto.CreateRestockRequest;
import com.example.distrobackend.dto.RestockRequestResponse;
import com.example.distrobackend.dto.UpdateRestockRequestStatus;
import com.example.distrobackend.dto.UpdateStockItemRequest;
import com.example.distrobackend.dto.CreateDistributorOfferRequest;
import com.example.distrobackend.dto.UpdateDistributorOfferRequest;
import com.example.distrobackend.repository.OrganizationRepository;
import com.example.distrobackend.repository.StockItemRepository;
import com.example.distrobackend.repository.StockMovementRepository;
import com.example.distrobackend.repository.RestockRequestRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.repository.WarehouseRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class StockService {

    private final StockItemRepository stockItemRepository;
    private final StockMovementRepository stockMovementRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final RestockRequestRepository restockRequestRepository;
    private final WarehouseRepository warehouseRepository;
    private final ProductAuthorizationService productAuthorizationService;
    private final PayoutDestinationEligibilityService payoutEligibilityService;

    @Transactional(readOnly = true)
    public Page<StockItemResponse> list(AuthenticatedUser user, Pageable pageable) {
        UUID organizationId = organizationId(user);
        return stockItemRepository.findByOrganization_Id(organizationId, pageable)
                .map(StockItemResponse::from);
    }

    @Transactional(readOnly = true)
    public Page<StockItemResponse> listLowStock(AuthenticatedUser user, Pageable pageable) {
        UUID organizationId = organizationId(user);
        return stockItemRepository.findLowStockByOrganizationId(organizationId, pageable)
                .map(StockItemResponse::from);
    }

    @Transactional(readOnly = true)
    public Page<ProductResponse> catalog(AuthenticatedUser user, String category, Pageable pageable) {
        return catalog(user, category, null, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ProductResponse> catalog(AuthenticatedUser user, String category, String search,
                                         UUID manufacturerId, Pageable pageable) {
        requireCatalogRole(user);
        String normalizedCategory = normalizeFilter(category);
        String normalizedSearch = normalizeFilter(search);
        if (normalizedSearch.length() > 100) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Search must not exceed 100 characters");
        }
        Pageable stablePageable = stablePageable(pageable);
        Page<StockItem> items = switch (user.role()) {
            case SUPER_ADMIN -> stockItemRepository.findActiveCatalogForPlatform(
                    normalizedCategory, normalizedSearch, manufacturerId, stablePageable);
            case CUSTOMER -> stockItemRepository.findActiveCatalog(
                    normalizedCategory, normalizedSearch, manufacturerId, stablePageable);
            case MANUFACTURER_ADMIN, MANUFACTURER_STAFF ->
                    stockItemRepository.findManufacturerManagementCatalog(
                            requiredCatalogOrganization(user), normalizedSearch, stablePageable);
            case DISTRIBUTOR_ADMIN, DISTRIBUTOR_STAFF ->
                    stockItemRepository.findDistributorMasterCatalog(
                            normalizedSearch, normalizedCategory, manufacturerId, stablePageable);
            default -> throw new ApiException(ErrorCode.ACCESS_DENIED);
        };
        return items.map(ProductResponse::from);
    }

    private static String normalizeFilter(String value) {
        return value == null || value.isBlank() ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static Pageable stablePageable(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()) return pageable;
        org.springframework.data.domain.Sort sort = pageable.getSort();
        if (sort.isUnsorted()) {
            sort = org.springframework.data.domain.Sort.by(StockItem::getName).ascending();
        }
        // Always append the typed identifier order so equal-name rows have a
        // deterministic page boundary. Spring Data's typed Sort avoids string
        // property references that can silently drift from the entity model.
        sort = sort.and(org.springframework.data.domain.Sort.by(StockItem::getId).ascending());
        return org.springframework.data.domain.PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
    }
    @Transactional(readOnly = true)
    public ProductResponse catalogItem(AuthenticatedUser user, UUID productId) {
        requireCatalogRole(user);
        StockItem item = stockItemRepository.findById(productId)
                .filter(this::isPublishedAndActive)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        boolean visible = switch (user.role()) {
            case SUPER_ADMIN -> true;
            case CUSTOMER -> item.getSourceStockItem() != null
                    && item.getOrganization() != null
                    && item.getOrganization().getType() == Organizationtype.DISTRIBUTOR
                    && item.getSourceStockItem().getOrganization() != null
                    && item.getSourceStockItem().getOrganization().getType() == Organizationtype.MANUFACTURER
                    && isPublishedAndActive(item.getSourceStockItem())
                    && item.getWarehouse() != null && item.getWarehouse().isActive();
            case MANUFACTURER_ADMIN, MANUFACTURER_STAFF -> user.organizationId() != null
                    && item.getOrganization() != null
                    && item.getOrganization().getType() == Organizationtype.MANUFACTURER
                    && user.organizationId().equals(item.getOrganization().getId());
            case DISTRIBUTOR_ADMIN, DISTRIBUTOR_STAFF -> user.organizationId() != null
                    && ((item.getOrganization() != null
                    && item.getOrganization().getType() == Organizationtype.MANUFACTURER)
                    || (item.getOrganization() != null
                    && user.organizationId().equals(item.getOrganization().getId())
                    && item.getSourceStockItem() != null
                    && item.getSourceStockItem().getOrganization() != null
                    && item.getSourceStockItem().getOrganization().getType() == Organizationtype.MANUFACTURER
                    && isPublishedAndActive(item.getSourceStockItem())
                    && item.getWarehouse() != null && item.getWarehouse().isActive()));
            default -> false;
        };
        if (!visible) throw new ApiException(ErrorCode.ACCESS_DENIED);
        return ProductResponse.from(item);
    }

    @Transactional(readOnly = true)
    public java.util.List<String> categories(AuthenticatedUser user) {
        requireCatalogRole(user);
        return switch (user.role()) {
            case SUPER_ADMIN -> stockItemRepository.findActiveCategoriesForPlatform();
            case CUSTOMER -> stockItemRepository.findActiveCategories();
            case MANUFACTURER_ADMIN, MANUFACTURER_STAFF ->
                    stockItemRepository.findActiveCategoriesForOrganization(requiredCatalogOrganization(user));
            case DISTRIBUTOR_ADMIN, DISTRIBUTOR_STAFF ->
                    stockItemRepository.findActiveCategoriesForDistributor(
                            requiredCatalogOrganization(user), Organizationtype.MANUFACTURER);
            default -> throw new ApiException(ErrorCode.ACCESS_DENIED);
        };
    }

    @Transactional(readOnly = true)
    public Page<StockItemResponse> availability(AuthenticatedUser user, UUID organizationId, Pageable pageable) {
        if (user == null || user.organizationId() == null
                || !user.organizationId().equals(organizationId)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        Organization organization = organizationRepository.findById(organizationId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND));
        if (organization.getType() != Organizationtype.DISTRIBUTOR) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Availability is only supported for distributors");
        }
        return stockItemRepository.findByOrganization_IdAndActiveTrue(organizationId, pageable)
                .map(StockItemResponse::from);
    }

    @Transactional(readOnly = true)
    public StockItemResponse get(AuthenticatedUser user, UUID id) {
        return StockItemResponse.from(findItem(user, id));
    }

    @Transactional
    public StockItemResponse assignWarehouse(AuthenticatedUser user, UUID stockItemId, UUID warehouseId) {
        Organization manufacturer = organization(user);
        if (manufacturer.getType() != Organizationtype.MANUFACTURER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only manufacturers can assign source products to warehouses");
        }
        StockItem item = stockItemRepository.findByIdAndOrganizationIdForUpdateWithWarehouse(
                        stockItemId, manufacturer.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (item.getSourceStockItem() != null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Distributor offers use their configured warehouse");
        }
        Warehouse warehouse = warehouseRepository.findByIdAndOrganization_IdForUpdate(
                        warehouseId, manufacturer.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND, "Warehouse not found"));
        if (!warehouse.isActive()) throw new ApiException(ErrorCode.CONFLICT, "The selected warehouse is inactive");
        if (item.getWarehouse() != null && !item.getWarehouse().getId().equals(warehouseId)) {
            throw new ApiException(ErrorCode.CONFLICT, "Stock already belongs to another warehouse");
        }
        item.setWarehouse(warehouse);
        return StockItemResponse.from(stockItemRepository.saveAndFlush(item));
    }

    @Transactional
    public StockIntakeResponse receiveProductionStock(AuthenticatedUser user, UUID stockItemId,
                                                       CreateStockIntakeRequest request) {
        Organization manufacturer = organization(user);
        if (manufacturer.getType() != Organizationtype.MANUFACTURER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only manufacturers can record production stock intake");
        }
        StockItem item = stockItemRepository.findByIdAndOrganizationIdForUpdateWithWarehouse(
                        stockItemId, manufacturer.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (item.getSourceStockItem() != null || item.getWarehouse() == null || !item.getWarehouse().isActive()) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Production intake requires a manufacturer product assigned to an active warehouse");
        }
        String key = request.idempotencyKey().trim();
        var prior = stockMovementRepository.findByStockItem_IdAndIdempotencyKey(stockItemId, key);
        if (prior.isPresent()) {
            StockMovement movement = prior.get();
            if (movement.getMovementType() != StockMovementType.STOCK_INTAKE
                    || movement.getQuantityDelta() != request.quantity()
                    || !request.sourceReference().trim().equals(movement.getExternalReference())) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "The idempotency key was already used for a different stock intake");
            }
            return intakeResponse(item, movement, request.quantity());
        }
        int newQuantity;
        try {
            newQuantity = Math.addExact(item.getQuantityOnHand(), request.quantity());
        } catch (ArithmeticException ex) {
            throw new ApiException(ErrorCode.INVALID_STOCK_ADJUSTMENT,
                    "Stock intake exceeds the supported quantity range");
        }
        item.setQuantityOnHand(newQuantity);
        stockItemRepository.save(item);
        StockMovement movement = new StockMovement();
        movement.setStockItem(item);
        movement.setMovementType(StockMovementType.STOCK_INTAKE);
        movement.setQuantityDelta(request.quantity());
        movement.setReferenceType("PRODUCTION_RECEIPT");
        movement.setExternalReference(request.sourceReference().trim());
        movement.setIdempotencyKey(key);
        movement.setPerformedBy(userRepository.getReferenceById(user.userId()));
        movement.setNote(trimToNull(request.note()));
        movement = stockMovementRepository.saveAndFlush(movement);
        return intakeResponse(item, movement, request.quantity());
    }

    private StockIntakeResponse intakeResponse(StockItem item, StockMovement movement, int intakeQuantity) {
        return new StockIntakeResponse(movement.getId(), item.getId(),
                item.getWarehouse().getId(), intakeQuantity, item.getQuantityOnHand(),
                item.getReservedQuantity(), item.getAvailableQuantity(), movement.getExternalReference(), "RECORDED");
    }

    @Transactional
    public StockItemResponse create(AuthenticatedUser user, CreateStockItemRequest request) {
        Organization manufacturer = organization(user);
        if (manufacturer.getType() != Organizationtype.MANUFACTURER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only manufacturers can create source products");
        }
        UUID organizationId = manufacturer.getId();
        String sku = normalizeSku(request.sku());
        if (stockItemRepository.existsByOrganization_IdAndSkuIgnoreCase(organizationId, sku)) {
            throw new ApiException(ErrorCode.DUPLICATE_SKU);
        }

        StockItem item = new StockItem();
        item.setOrganization(manufacturer);
        item.setSku(sku);
        item.setName(request.name().trim());
        // The legacy JSON endpoint has no image field. Keep the product hidden
        // until the multipart lifecycle endpoint publishes it after image validation.
        item.setPublicationStatus(ProductPublicationStatus.DRAFT);
        item.setCategory(trimToNull(request.category()));
        item.setUnitPrice(request.unitPrice());
        item.setQuantityOnHand(request.initialQuantity());
        item.setReorderThreshold(request.reorderThreshold());
        item.setActive(false);
        stockItemRepository.saveAndFlush(item);

        if (request.initialQuantity() > 0) {
            StockMovement openingMovement = new StockMovement();
            openingMovement.setStockItem(item);
            openingMovement.setMovementType(StockMovementType.RESTOCK_IN);
            openingMovement.setQuantityDelta(request.initialQuantity());
            openingMovement.setReferenceType("OPENING_BALANCE");
            openingMovement.setPerformedBy(userRepository.getReferenceById(user.userId()));
            openingMovement.setNote("Opening stock");
            stockMovementRepository.save(openingMovement);
        }
        return StockItemResponse.from(item);
    }

    @Transactional
    public StockItemResponse createDistributorOffer(
            AuthenticatedUser user, CreateDistributorOfferRequest request) {
        Organization distributor = organization(user);
        if (distributor.getType() != Organizationtype.DISTRIBUTOR) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only distributors can create offers");
        }
        payoutEligibilityService.requireAnyEnabledDestination(distributor.getId());

        StockItem source = stockItemRepository.findById(request.sourceStockItemId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (source.getOrganization() == null
                || source.getOrganization().getType() != Organizationtype.MANUFACTURER
                || source.getSourceStockItem() != null
                || !source.isActive()) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "The source stock item must be an active manufacturer product");
        }
        if (!productAuthorizationService.isApproved(source.getId(), distributor.getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "The distributor is not authorized to offer this manufacturer product");
        }

        Warehouse warehouse = warehouseRepository
                .findByIdAndOrganization_IdForUpdate(request.warehouseId(), distributor.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND,
                        "Warehouse not found for this distributor"));
        if (!warehouse.isActive()) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "The selected warehouse is inactive and cannot receive an offer");
        }

        String sku = normalizeSku(request.sku());
        if (stockItemRepository.existsByOrganization_IdAndSkuIgnoreCase(distributor.getId(), sku)) {
            throw new ApiException(ErrorCode.DUPLICATE_SKU);
        }

        StockItem offer = new StockItem();
        offer.setOrganization(distributor);
        offer.setSourceStockItem(source);
        offer.setWarehouse(warehouse);
        offer.setSku(sku);
        offer.setName(source.getName());
        offer.setCategory(source.getCategory());
        offer.setBrand(source.getBrand());
        offer.setUnit(source.getUnit());
        offer.setDescription(source.getDescription());
        offer.setPublicationStatus(source.getPublicationStatus());
        offer.setImageAvailable(source.isImageAvailable());
        offer.setUnitPrice(request.sellingPrice());
        offer.setQuantityOnHand(0);
        offer.setReservedQuantity(0);
        offer.setReorderThreshold(request.reorderThreshold());
        offer.setActive(true);
        return StockItemResponse.from(stockItemRepository.saveAndFlush(offer));
    }

    @Transactional
    public StockItemResponse updateDistributorOffer(
            AuthenticatedUser user, UUID id, UpdateDistributorOfferRequest request) {
        if (request.isEmpty()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "At least one offer field must be supplied");
        }
        Organization distributor = organization(user);
        if (distributor.getType() != Organizationtype.DISTRIBUTOR) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        StockItem offer = stockItemRepository.findByIdAndOrganizationIdForUpdate(id, distributor.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (offer.getSourceStockItem() == null || offer.getWarehouse() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "The selected stock item is not a distributor offer");
        }
        Warehouse warehouse = warehouseRepository
                .findByIdAndOrganization_IdForUpdate(offer.getWarehouse().getId(), distributor.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND,
                        "Warehouse not found for this distributor"));
        if (request.active() != null && request.active() && !warehouse.isActive()) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "An offer cannot be activated while its warehouse is inactive");
        }
        if (request.active() != null && request.active()) {
            payoutEligibilityService.requireAnyEnabledDestination(distributor.getId());
        }
        if (request.sellingPrice() != null) offer.setUnitPrice(request.sellingPrice());
        if (request.reorderThreshold() != null) offer.setReorderThreshold(request.reorderThreshold());
        if (request.active() != null) offer.setActive(request.active());
        return StockItemResponse.from(stockItemRepository.save(offer));
    }

    @Transactional
    public StockItemResponse update(AuthenticatedUser user, UUID id, UpdateStockItemRequest request) {
        if (request.name() == null && request.category() == null && request.unitPrice() == null
                && request.reorderThreshold() == null && request.active() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "At least one product field must be supplied");
        }
        StockItem item = findItem(user, id);
        if (request.name() != null) {
            String name = request.name().trim();
            if (name.isEmpty()) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Product name must not be blank");
            }
            item.setName(name);
        }
        if (request.category() != null) {
            item.setCategory(trimToNull(request.category()));
        }
        if (request.unitPrice() != null) {
            item.setUnitPrice(request.unitPrice());
        }
        if (request.reorderThreshold() != null) {
            item.setReorderThreshold(request.reorderThreshold());
        }
        if (request.active() != null) {
            if (request.active()) {
                if (!item.isActive()
                        || item.getPublicationStatus() != ProductPublicationStatus.PUBLISHED) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            "Use the product publication endpoint to publish a product");
                }
                // An already-active product remains active; this makes the
                // legacy metadata update idempotent without granting activation.
            } else {
                item.setActive(false);
            }
        }
        return StockItemResponse.from(stockItemRepository.save(item));
    }

    @Transactional
    public StockMovementResponse adjust(
            AuthenticatedUser user, UUID id, StockAdjustmentRequest request) {
        UUID organizationId = organizationId(user);
        StockItem item = stockItemRepository.findByIdAndOrganizationIdForUpdate(id, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        validateMovement(request.movementType(), request.quantityDelta());

        int newQuantity;
        try {
            newQuantity = Math.addExact(item.getQuantityOnHand(), request.quantityDelta());
        } catch (ArithmeticException ex) {
            throw new ApiException(ErrorCode.INVALID_STOCK_ADJUSTMENT);
        }
        if (newQuantity < item.getReservedQuantity()) {
            throw new InsufficientStockException();
        }

        item.setQuantityOnHand(newQuantity);
        stockItemRepository.save(item);

        StockMovement movement = new StockMovement();
        movement.setStockItem(item);
        movement.setMovementType(request.movementType());
        movement.setQuantityDelta(request.quantityDelta());
        movement.setReferenceType(trimToNull(request.referenceType()));
        movement.setReferenceId(request.referenceId());
        movement.setPerformedBy(userRepository.getReferenceById(user.userId()));
        movement.setNote(trimToNull(request.note()));
        return StockMovementResponse.from(stockMovementRepository.saveAndFlush(movement));
    }

    @Transactional(readOnly = true)
    public Page<StockMovementResponse> movements(
            AuthenticatedUser user, UUID id, Pageable pageable) {
        UUID organizationId = organizationId(user);
        findItem(user, id);
        return stockMovementRepository
                .findByStockItem_IdAndStockItem_Organization_IdOrderByCreatedAtDesc(id, organizationId, pageable)
                .map(StockMovementResponse::from);
    }

    @Transactional
    public RestockRequestResponse createRestockRequest(
            AuthenticatedUser user, CreateRestockRequest request) {
        Organization distributor = organization(user);
        if (distributor.getType() != Organizationtype.DISTRIBUTOR) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }

        StockItem stockItem = stockItemRepository.findByIdAndOrganization_Id(
                        request.stockItemId(), distributor.getId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
        if (stockItem.getSourceStockItem() == null
                || stockItem.getSourceStockItem().getOrganization() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Restock requests must target a distributor offer linked to a manufacturer product");
        }
        Organization manufacturer = organizationRepository.findById(request.manufacturerOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND));
        if (manufacturer.getType() != Organizationtype.MANUFACTURER) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Restock requests must target a manufacturer");
        }
        if (!manufacturer.getId().equals(stockItem.getSourceStockItem().getOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "The requested manufacturer does not own the source product");
        }

        RestockRequest restockRequest = new RestockRequest();
        restockRequest.setDistributorOrganization(distributor);
        restockRequest.setManufacturerOrganization(manufacturer);
        restockRequest.setStockItem(stockItem);
        restockRequest.setRequestedQuantity(request.requestedQuantity());
        restockRequest.setRequestedBy(userRepository.getReferenceById(user.userId()));
        restockRequest.setNote(trimToNull(request.note()));
        return RestockRequestResponse.from(restockRequestRepository.saveAndFlush(restockRequest));
    }

    @Transactional(readOnly = true)
    public Page<RestockRequestResponse> restockRequests(
            AuthenticatedUser user, Pageable pageable) {
        UUID organizationId = organizationId(user);
        Page<RestockRequestResponse> requests;
        if (user.role().organizationtype() == Organizationtype.MANUFACTURER) {
            requests = restockRequestRepository
                    .findByManufacturerOrganization_IdOrderByCreatedAtDesc(organizationId, pageable)
                    .map(RestockRequestResponse::from);
        } else if (user.role().organizationtype() == Organizationtype.DISTRIBUTOR) {
            requests = restockRequestRepository
                    .findByDistributorOrganization_IdOrderByCreatedAtDesc(organizationId, pageable)
                    .map(RestockRequestResponse::from);
        } else {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return requests;
    }

    @Transactional
    public RestockRequestResponse updateRestockRequestStatus(
            AuthenticatedUser user, UUID id, UpdateRestockRequestStatus request) {
        UUID organizationId = organizationId(user);
        RestockRequest restockRequest;
        if (user.role().organizationtype() == Organizationtype.MANUFACTURER) {
            restockRequest = restockRequestRepository.findByIdAndManufacturerOrganization_Id(id, organizationId)
                    .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND));
            if (request.status() != RestockRequestStatus.APPROVED
                    && request.status() != RestockRequestStatus.REJECTED) {
                throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION);
            }
        } else if (user.role().organizationtype() == Organizationtype.DISTRIBUTOR) {
            restockRequest = restockRequestRepository.findByIdAndDistributorOrganization_Id(id, organizationId)
                    .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.NOT_FOUND));
            if (request.status() != RestockRequestStatus.CANCELLED) {
                throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION);
            }
        } else {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }

        if (restockRequest.getStatus() != RestockRequestStatus.PENDING) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION);
        }
        restockRequest.setStatus(request.status());
        if (request.note() != null) {
            restockRequest.setNote(trimToNull(request.note()));
        }
        return RestockRequestResponse.from(restockRequestRepository.save(restockRequest));
    }

    private Organization organization(AuthenticatedUser user) {
        UUID id = organizationId(user);
        Organization organization = organizationRepository.findById(id)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCESS_DENIED));
        if (user.organizationType() != null && organization.getType() != user.organizationType()) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return organization;
    }

    private StockItem findItem(AuthenticatedUser user, UUID id) {
        return stockItemRepository.findByIdAndOrganization_Id(id, organizationId(user))
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.STOCK_ITEM_NOT_FOUND));
    }

    private static UUID organizationId(AuthenticatedUser user) {
        if (user == null || user.organizationId() == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return user.organizationId();
    }

    private static UUID requiredCatalogOrganization(AuthenticatedUser user) {
        if (user == null || user.organizationId() == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return user.organizationId();
    }

    private static void requireCatalogRole(AuthenticatedUser user) {
        if (user == null || user.role() == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    private boolean isPublishedAndActive(StockItem item) {
        return item != null && item.isActive()
                && item.getPublicationStatus() == ProductPublicationStatus.PUBLISHED;
    }

    private static void validateMovement(StockMovementType type, Integer delta) {
        if (type == null || delta == null || delta == 0
                || (type == StockMovementType.RESTOCK_IN && delta < 0)
                || (type == StockMovementType.RETURN && delta < 0)
                || (type == StockMovementType.SALE_OUT && delta > 0)
                || (type == StockMovementType.DAMAGE && delta > 0)) {
            throw new ApiException(ErrorCode.INVALID_STOCK_ADJUSTMENT);
        }
    }

    private static String normalizeSku(String sku) {
        return sku.trim().toUpperCase(Locale.ROOT);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
