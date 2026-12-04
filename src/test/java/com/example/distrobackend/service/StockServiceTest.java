package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.StockItem;
import com.example.distrobackend.Domain.entity.StockMovement;
import com.example.distrobackend.Domain.entity.Warehouse;
import com.example.distrobackend.Domain.enums.StockMovementType;
import com.example.distrobackend.Domain.enums.Organizationtype;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.InsufficientStockException;
import com.example.distrobackend.dto.StockAdjustmentRequest;
import com.example.distrobackend.dto.StockItemResponse;
import com.example.distrobackend.dto.CreateRestockRequest;
import com.example.distrobackend.dto.CreateDistributorOfferRequest;
import com.example.distrobackend.dto.CreateStockIntakeRequest;
import com.example.distrobackend.dto.UpdateDistributorOfferRequest;
import com.example.distrobackend.repository.WarehouseRepository;
import com.example.distrobackend.repository.OrganizationRepository;
import com.example.distrobackend.repository.StockItemRepository;
import com.example.distrobackend.repository.StockMovementRepository;
import com.example.distrobackend.repository.RestockRequestRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockServiceTest {

    @Mock
    private StockItemRepository stockItemRepository;

    @Mock
    private StockMovementRepository stockMovementRepository;

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private RestockRequestRepository restockRequestRepository;

    @Mock
    private WarehouseRepository warehouseRepository;

    @Mock
    private ProductAuthorizationService productAuthorizationService;

    @Mock
    private PayoutDestinationEligibilityService payoutEligibilityService;

    @InjectMocks
    private StockService stockService;

    private AuthenticatedUser user;
    private UUID organizationId;
    private UUID stockItemId;

    @BeforeEach
    void setUp() {
        organizationId = UUID.randomUUID();
        stockItemId = UUID.randomUUID();
        user = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.DISTRIBUTOR_STAFF, organizationId, null,
                Instant.now().plusSeconds(60));
    }

    @Test
    void outboundMovementDecreasesQuantityAndCreatesLedgerEntry() {
        StockItem item = itemWithQuantity(10);
        when(stockItemRepository.findByIdAndOrganizationIdForUpdate(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));
        when(stockMovementRepository.saveAndFlush(any(StockMovement.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        stockService.adjust(user, stockItemId,
                new StockAdjustmentRequest(StockMovementType.SALE_OUT, -3, "ORDER", null, "Sale"));

        assertThat(item.getQuantityOnHand()).isEqualTo(7);
        verify(stockItemRepository).save(item);
        verify(stockMovementRepository).saveAndFlush(any(StockMovement.class));
    }

    @Test
    void outboundMovementCannotCreateNegativeInventory() {
        StockItem item = itemWithQuantity(2);
        when(stockItemRepository.findByIdAndOrganizationIdForUpdate(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));

        assertThatThrownBy(() -> stockService.adjust(user, stockItemId,
                new StockAdjustmentRequest(StockMovementType.SALE_OUT, -3, null, null, null)))
                .isInstanceOf(InsufficientStockException.class);

        verify(stockItemRepository, never()).save(item);
        verify(stockMovementRepository, never()).saveAndFlush(any());
    }

    @Test
    void movementTypeMustMatchQuantityDirection() {
        StockItem item = itemWithQuantity(10);
        when(stockItemRepository.findByIdAndOrganizationIdForUpdate(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));

        assertThatThrownBy(() -> stockService.adjust(user, stockItemId,
                new StockAdjustmentRequest(StockMovementType.RESTOCK_IN, -1, null, null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessage("The stock movement type and quantity delta are inconsistent");

        verify(stockItemRepository, never()).save(item);
    }

    @Test
    void availabilityCannotBeReadAcrossOrganizations() {
        UUID requestedOrganizationId = UUID.randomUUID();

        assertThatThrownBy(() -> stockService.availability(user, requestedOrganizationId,
                org.springframework.data.domain.PageRequest.of(0, 20)))
                .isInstanceOf(ApiException.class)
                .hasMessage("You do not have permission to access this resource");

        verifyNoInteractions(organizationRepository, stockItemRepository);
    }

    @Test
    void partialUpdateMustContainAtLeastOneField() {
        assertThatThrownBy(() -> stockService.update(user, stockItemId,
                new com.example.distrobackend.dto.UpdateStockItemRequest(null, null, null, null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessage("At least one product field must be supplied");

        verifyNoInteractions(stockItemRepository);
    }

    @Test
    void legacyJsonCreateStartsAsDraftUntilProductIsPublishedWithAnImage() {
        UUID manufacturerId = UUID.randomUUID();
        com.example.distrobackend.Domain.entity.Organization manufacturer = organization(
                manufacturerId, Organizationtype.MANUFACTURER);
        AuthenticatedUser manufacturerAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.MANUFACTURER_ADMIN, manufacturerId,
                Organizationtype.MANUFACTURER, Instant.now().plusSeconds(60));
        when(organizationRepository.findById(manufacturerId)).thenReturn(java.util.Optional.of(manufacturer));
        when(stockItemRepository.existsByOrganization_IdAndSkuIgnoreCase(manufacturerId, "MFG-1"))
                .thenReturn(false);
        when(stockItemRepository.saveAndFlush(any(StockItem.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        StockItemResponse response = stockService.create(manufacturerAdmin,
                new com.example.distrobackend.dto.CreateStockItemRequest(
                        "mfg-1", "Cement", "Building", new java.math.BigDecimal("10.00"), 0, 0));

        assertThat(response.active()).isFalse();
        assertThat(response.publicationStatus())
                .isEqualTo(com.example.distrobackend.Domain.enums.ProductPublicationStatus.DRAFT);
    }

    @Test
    void legacyJsonUpdateCannotPublishAProduct() {
        UUID manufacturerId = UUID.randomUUID();
        com.example.distrobackend.Domain.entity.Organization manufacturer = organization(
                manufacturerId, Organizationtype.MANUFACTURER);
        AuthenticatedUser manufacturerAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.MANUFACTURER_ADMIN, manufacturerId,
                Organizationtype.MANUFACTURER, Instant.now().plusSeconds(60));
        StockItem item = itemWithQuantity(0);
        item.setOrganization(manufacturer);
        item.setPublicationStatus(com.example.distrobackend.Domain.enums.ProductPublicationStatus.DRAFT);
        when(stockItemRepository.findByIdAndOrganization_Id(stockItemId, manufacturerId))
                .thenReturn(java.util.Optional.of(item));

        assertThatThrownBy(() -> stockService.update(manufacturerAdmin, stockItemId,
                new com.example.distrobackend.dto.UpdateStockItemRequest(null, null, null, null, true)))
                .isInstanceOf(ApiException.class)
                .hasMessage("Use the product publication endpoint to publish a product");

        verify(stockItemRepository, never()).save(any(StockItem.class));
    }

    @Test
    void legacyJsonUpdateTreatsActiveTrueAsNoOpForAnAlreadyActiveProduct() {
        UUID manufacturerId = UUID.randomUUID();
        com.example.distrobackend.Domain.entity.Organization manufacturer = organization(
                manufacturerId, Organizationtype.MANUFACTURER);
        AuthenticatedUser manufacturerAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.MANUFACTURER_ADMIN, manufacturerId,
                Organizationtype.MANUFACTURER, Instant.now().plusSeconds(60));
        StockItem item = itemWithQuantity(0);
        item.setOrganization(manufacturer);
        item.setActive(true);
        item.setPublicationStatus(com.example.distrobackend.Domain.enums.ProductPublicationStatus.PUBLISHED);
        when(stockItemRepository.findByIdAndOrganization_Id(stockItemId, manufacturerId))
                .thenReturn(java.util.Optional.of(item));
        when(stockItemRepository.save(any(StockItem.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        StockItemResponse response = stockService.update(manufacturerAdmin, stockItemId,
                new com.example.distrobackend.dto.UpdateStockItemRequest(null, null, null, null, true));

        assertThat(response.active()).isTrue();
        verify(stockItemRepository).save(item);
    }

    @Test
    void outboundMovementCannotConsumeReservedUnits() {
        StockItem item = itemWithQuantity(10);
        item.setReservedQuantity(8);
        when(stockItemRepository.findByIdAndOrganizationIdForUpdate(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));

        assertThatThrownBy(() -> stockService.adjust(user, stockItemId,
                new StockAdjustmentRequest(StockMovementType.SALE_OUT, -3, null, null, null)))
                .isInstanceOf(InsufficientStockException.class);

        verify(stockItemRepository, never()).save(item);
    }

    @Test
    void distributorCatalogReturnsPublishedCanonicalProductsWithFiltersAndStablePagination() {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        var stable = org.springframework.data.domain.PageRequest.of(0, 20,
                org.springframework.data.domain.Sort.by("name").ascending()
                        .and(org.springframework.data.domain.Sort.by("id").ascending()));
        when(stockItemRepository.findDistributorMasterCatalog("", "", null, stable))
                .thenReturn(org.springframework.data.domain.Page.empty());

        stockService.catalog(user, null, "  ", null, pageable);

        verify(stockItemRepository).findDistributorMasterCatalog("", "", null, stable);
    }
    @Test
    void customerCatalogCanBrowseAcrossOrganizations() {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        var stable = org.springframework.data.domain.PageRequest.of(0, 20,
                org.springframework.data.domain.Sort.by("name").ascending()
                        .and(org.springframework.data.domain.Sort.by("id").ascending()));
        AuthenticatedUser customer = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.CUSTOMER, null, null, Instant.now().plusSeconds(60));
        when(stockItemRepository.findActiveCatalog(eq(""), eq(""), eq(null), eq(stable)))
                .thenReturn(org.springframework.data.domain.Page.empty());

        stockService.catalog(customer, null, pageable);

        verify(stockItemRepository).findActiveCatalog("", "", null, stable);
    }
    @Test
    void superAdminCanBrowseActiveProductsAcrossOrganizations() {
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        var stable = org.springframework.data.domain.PageRequest.of(0, 20,
                org.springframework.data.domain.Sort.by("name").ascending()
                        .and(org.springframework.data.domain.Sort.by("id").ascending()));
        AuthenticatedUser superAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.SUPER_ADMIN, null, null, Instant.now().plusSeconds(60));
        when(stockItemRepository.findActiveCatalogForPlatform(eq(""), eq(""), eq(null), eq(stable)))
                .thenReturn(org.springframework.data.domain.Page.empty());

        stockService.catalog(superAdmin, null, pageable);

        verify(stockItemRepository).findActiveCatalogForPlatform("", "", null, stable);
    }
    @Test
    void superAdminCanBrowsePlatformProductCategories() {
        AuthenticatedUser superAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.SUPER_ADMIN, null, null, Instant.now().plusSeconds(60));
        when(stockItemRepository.findActiveCategoriesForPlatform())
                .thenReturn(java.util.List.of("Food", "Medicine"));

        assertThat(stockService.categories(superAdmin)).containsExactly("Food", "Medicine");

        verify(stockItemRepository).findActiveCategoriesForPlatform();
    }

    @Test
    void driverCannotBrowseTheProductCatalog() {
        AuthenticatedUser driver = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.DRIVER, null, null, Instant.now().plusSeconds(60));

        assertThatThrownBy(() -> stockService.catalog(
                driver, null, org.springframework.data.domain.PageRequest.of(0, 20)))
                .isInstanceOf(ApiException.class)
                .hasMessage("You do not have permission to access this resource");
        verifyNoInteractions(stockItemRepository);
    }

    @Test
    void distributorCanCreateRestockRequestForOwnedStock() {
        com.example.distrobackend.Domain.entity.Organization distributor = organization(
                organizationId, Organizationtype.DISTRIBUTOR);
        UUID manufacturerId = UUID.randomUUID();
        com.example.distrobackend.Domain.entity.Organization manufacturer = organization(
                manufacturerId, Organizationtype.MANUFACTURER);
        StockItem item = itemWithQuantity(2);
        item.setSku("SKU-1");
        StockItem source = itemWithQuantity(0);
        source.setId(UUID.randomUUID());
        source.setOrganization(manufacturer);
        item.setSourceStockItem(source);
        com.example.distrobackend.Domain.entity.User requester = new com.example.distrobackend.Domain.entity.User();
        requester.setId(user.userId());

        when(organizationRepository.findById(organizationId)).thenReturn(java.util.Optional.of(distributor));
        when(organizationRepository.findById(manufacturerId)).thenReturn(java.util.Optional.of(manufacturer));
        when(stockItemRepository.findByIdAndOrganization_Id(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));
        when(userRepository.getReferenceById(user.userId())).thenReturn(requester);
        when(restockRequestRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var response = stockService.createRestockRequest(user,
                new CreateRestockRequest(stockItemId, manufacturerId, 20, "Urgent restock"));

        assertThat(response.stockItemSku()).isEqualTo("SKU-1");
        assertThat(response.requestedQuantity()).isEqualTo(20);
        assertThat(response.status()).isEqualTo(com.example.distrobackend.Domain.enums.RestockRequestStatus.PENDING);
        verify(restockRequestRepository).saveAndFlush(any());
    }

    @Test
    void distributorCanCreateOfferOnlyForManufacturerSourceAndOwnedWarehouse() {
        var distributor = organization(organizationId, Organizationtype.DISTRIBUTOR);
        UUID manufacturerId = UUID.randomUUID();
        var manufacturer = organization(manufacturerId, Organizationtype.MANUFACTURER);
        StockItem source = itemWithQuantity(50);
        source.setOrganization(manufacturer);
        source.setName("Cement");
        source.setCategory("cement");
        source.setSku("MFG-CEMENT");
        Warehouse warehouse = new Warehouse();
        warehouse.setId(UUID.randomUUID());
        warehouse.setOrganization(distributor);
        warehouse.setActive(true);

        when(organizationRepository.findById(organizationId)).thenReturn(java.util.Optional.of(distributor));
        when(stockItemRepository.findById(source.getId())).thenReturn(java.util.Optional.of(source));
        when(productAuthorizationService.isApproved(source.getId(), organizationId)).thenReturn(true);
        when(warehouseRepository.findByIdAndOrganization_IdForUpdate(
                warehouse.getId(), organizationId)).thenReturn(java.util.Optional.of(warehouse));
        when(stockItemRepository.existsByOrganization_IdAndSkuIgnoreCase(organizationId, "DIST-CEMENT"))
                .thenReturn(false);
        when(stockItemRepository.saveAndFlush(any(StockItem.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var response = stockService.createDistributorOffer(user,
                new CreateDistributorOfferRequest(source.getId(), warehouse.getId(),
                        "dist-cement", new java.math.BigDecimal("1200.00"), 5));

        assertThat(response.organizationId()).isEqualTo(organizationId);
        assertThat(response.quantityOnHand()).isZero();
        verify(stockItemRepository).saveAndFlush(any(StockItem.class));
    }

    @Test
    void distributorCannotReactivateOfferInInactiveWarehouse() {
        var distributor = organization(organizationId, Organizationtype.DISTRIBUTOR);
        Warehouse warehouse = new Warehouse();
        warehouse.setId(UUID.randomUUID());
        warehouse.setOrganization(distributor);
        warehouse.setActive(false);
        StockItem offer = itemWithQuantity(0);
        offer.setOrganization(distributor);
        offer.setWarehouse(warehouse);
        offer.setSourceStockItem(new StockItem());

        when(organizationRepository.findById(organizationId)).thenReturn(java.util.Optional.of(distributor));
        when(stockItemRepository.findByIdAndOrganizationIdForUpdate(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(offer));
        when(warehouseRepository.findByIdAndOrganization_IdForUpdate(
                warehouse.getId(), organizationId)).thenReturn(java.util.Optional.of(warehouse));

        assertThatThrownBy(() -> stockService.updateDistributorOffer(user, stockItemId,
                new UpdateDistributorOfferRequest(null, null, true)))
                .isInstanceOf(ApiException.class)
                .hasMessage("An offer cannot be activated while its warehouse is inactive");
        verify(stockItemRepository, never()).save(any(StockItem.class));
    }

    @Test
    void manufacturerProductionIntakeAddsStockAndIsIdempotent() {
        var manufacturer = organization(organizationId, Organizationtype.MANUFACTURER);
        user = new AuthenticatedUser(UUID.randomUUID(), UserRole.MANUFACTURER_STAFF, organizationId,
                Organizationtype.MANUFACTURER, Instant.now().plusSeconds(60));
        StockItem item = itemWithQuantity(8);
        item.setOrganization(manufacturer);
        Warehouse warehouse = new Warehouse();
        warehouse.setId(UUID.randomUUID());
        warehouse.setActive(true);
        item.setWarehouse(warehouse);
        when(organizationRepository.findById(organizationId)).thenReturn(java.util.Optional.of(manufacturer));
        when(stockItemRepository.findByIdAndOrganizationIdForUpdateWithWarehouse(stockItemId, organizationId))
                .thenReturn(java.util.Optional.of(item));
        when(stockMovementRepository.findByStockItem_IdAndIdempotencyKey(stockItemId, "batch-7"))
                .thenReturn(java.util.Optional.empty());
        when(stockMovementRepository.saveAndFlush(any(StockMovement.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var result = stockService.receiveProductionStock(user, stockItemId,
                new CreateStockIntakeRequest(5, "batch-7", "PROD-2026-007", "Finished goods"));

        assertThat(result.quantityOnHand()).isEqualTo(13);
        assertThat(result.availableQuantity()).isEqualTo(13);
        assertThat(item.getQuantityOnHand()).isEqualTo(13);
        verify(stockMovementRepository).saveAndFlush(org.mockito.ArgumentMatchers.argThat(movement ->
                movement.getMovementType() == StockMovementType.STOCK_INTAKE
                        && movement.getQuantityDelta() == 5
                        && "PROD-2026-007".equals(movement.getExternalReference())
                        && "batch-7".equals(movement.getIdempotencyKey())));
    }

    private static com.example.distrobackend.Domain.entity.Organization organization(
            UUID id, Organizationtype type) {
        com.example.distrobackend.Domain.entity.Organization organization =
                new com.example.distrobackend.Domain.entity.Organization();
        organization.setId(id);
        organization.setType(type);
        return organization;
    }

    private StockItem itemWithQuantity(int quantity) {
        StockItem item = new StockItem();
        item.setId(stockItemId);
        item.setQuantityOnHand(quantity);
        return item;
    }
}
