package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.*;
import com.example.distrobackend.Domain.enums.*;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.*;
import com.example.distrobackend.repository.*;
import com.example.distrobackend.Domain.enums.ManufacturerShipmentStatus;
import com.example.distrobackend.security.AuthenticatedUser;
import com.example.distrobackend.security.TripAccessService;
import com.example.distrobackend.integration.notification.EmailProviderClient;
import lombok.extern.slf4j.Slf4j;
import com.example.distrobackend.Domain.enums.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class TripService {

    private final TripRepository tripRepository;
    private final OrderRepository orderRepository;
    private final StockItemRepository stockItemRepository;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final TripLocationPingRepository locationPingRepository;
    private final TripStatusHistoryRepository tripStatusHistoryRepository;
    private final TripOperationalActionRepository tripOperationalActionRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final VehicleRepository vehicleRepository;
    private final ShipmentRepository shipmentRepository;
    private final SharedLoadRepository sharedLoadRepository;
    private final TripAccessService tripAccessService;
    private final OtpService otpService;
    private final OrderService orderService;
    private final SimpMessagingTemplate messagingTemplate;
    private final EmailProviderClient emailProviderClient;
    private final ShipmentService shipmentService;
    private final PurchaseOrderShipmentGroupRepository purchaseOrderShipmentGroupRepository;
    private final PurchaseOrderShipmentRepository purchaseOrderShipmentRepository;
    private final PurchaseOrderSettlementRepository purchaseOrderSettlementRepository;
    private final PurchaseOrderShipmentService purchaseOrderShipmentService;
    private final ActivityAuditService activityAuditService;
    private final RoutePlanningService routePlanningService;

    private final CustomerOrderReconciliationService customerOrderReconciliationService;

    private final ObjectProvider<NotificationService> notificationServiceProvider;

    private final ObjectProvider<TripStopRepository> tripStopRepositoryProvider;

    @Transactional
    public TripResponse createTrip(AuthenticatedUser actor, TripRequest request) {
        UUID organizationId = requireOrganization(actor);
        Organization organization = organizationRepository.findById(organizationId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Organization not found"));

        validateStopSequences(request);
        Set<Integer> sequences = new HashSet<>();
        Trip trip = new Trip();
        trip.setOrganization(organization);
        trip.setTripType(request.tripType());
        trip.setTripNumber("TRIP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        trip.setStatus(TripStatus.SCHEDULED);
        trip.setOriginName(request.origin().name());
        trip.setOriginAddress(request.origin().address());
        trip.setOriginLat(request.origin().latitude());
        trip.setOriginLng(request.origin().longitude());
        trip.setScheduledStartLabel(request.scheduledStartLabel());
        trip.setTotalDistanceKm(request.totalDistanceKm());

        boolean manufacturerTrip = actor.role() == UserRole.MANUFACTURER_ADMIN
                || actor.role() == UserRole.MANUFACTURER_STAFF;
        List<PurchaseOrderShipmentGroup> purchaseOrderGroups = new ArrayList<>();
        if (manufacturerTrip && request.tripType() == TripType.DELIVERY) {
            purchaseOrderGroups.addAll(buildManufacturerStops(actor, organizationId, trip, request));
        } else for (TripRequest.TripStopRequest stopReq : request.stops()) {
            if (!sequences.add(stopReq.sequence())) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Trip stop sequence numbers must be unique");
            }
            TripStop stop = new TripStop();
            stop.setSequence(stopReq.sequence());
            stop.setStatus(stopReq.sequence() == 1 ? StopStatus.IN_PROGRESS : StopStatus.PENDING);
            stop.setLocationName(stopReq.location().name());
            stop.setLocationAddress(stopReq.location().address());
            stop.setLocationLat(stopReq.location().latitude());
            stop.setLocationLng(stopReq.location().longitude());
            stop.setEtaLabel(stopReq.etaLabel());
            stop.setDistanceFromPreviousKm(stopReq.distanceFromPreviousKm());
            stop.setContactName(stopReq.contactName());
            stop.setContactPhone(stopReq.contactPhone());

            if (request.tripType() == TripType.DELIVERY) {
                if (stopReq.orderId() == null || stopReq.stockItemId() != null) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            manufacturerTrip
                                    ? "Delivery stops must reference exactly one purchase order"
                                    : "Delivery stops must reference exactly one order");
                }
                if (manufacturerTrip) {
                    purchaseOrderGroups.add(attachPurchaseOrder(actor, organizationId, stop, stopReq.orderId()));
                } else {
                    Order order = orderRepository.findByIdWithOwnership(stopReq.orderId())
                            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found"));
                    if (!organizationId.equals(order.getOrganization().getId())) {
                        throw new ApiException(ErrorCode.ACCESS_DENIED, "Order belongs to another organization");
                    }
                    stop.setOrder(order);
                }
            } else {
                if (stopReq.stockItemId() == null || stopReq.orderId() != null
                        || stopReq.restockQuantity() == null || stopReq.restockQuantity() < 1) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            "Restock stops require one stock item and a positive quantity");
                }
                StockItem stockItem = stockItemRepository
                        .findByIdAndOrganizationId(stopReq.stockItemId(), organizationId)
                        .orElseThrow(() -> new ApiException(ErrorCode.STOCK_NOT_FOUND));
                stop.setStockItem(stockItem);
                stop.setRestockQuantity(stopReq.restockQuantity());
            }
            trip.addStop(stop);
        }

        resolvePinsAndRoute(trip);
        requireMappedRoute(trip);
        Trip saved = tripRepository.save(trip);
        for (PurchaseOrderShipmentGroup group : purchaseOrderGroups) {
            group.setTrip(saved);
            group.setStatus(ManufacturerShipmentStatus.TRIP_ASSIGNED);
            purchaseOrderShipmentGroupRepository.save(group);
        }
        recordStatus(saved, null, TripStatus.SCHEDULED, actor, "Trip created");
        auditDelivery(actor, saved, "TRIP_CREATED", "Trip " + saved.getTripNumber() + " created", true);
        return TripResponse.from(saved, aggregateItems(saved));
    }

    @Transactional
    public TripResponse createFreightTrip(AuthenticatedUser actor, FreightTripRequest request) {
        if (actor == null || actor.role() == UserRole.CUSTOMER || actor.role() == UserRole.DRIVER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Role not authorized to create trips");
        }
        Vehicle vehicle = vehicleRepository.findByIdForUpdate(request.vehicleId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Vehicle not found"));
        if (actor.role() != UserRole.SUPER_ADMIN
                && !requireOrganization(actor).equals(vehicle.getOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        User driver = userRepository.findByIdForUpdate(request.driverId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Driver not found"));
        if (driver.getRole() != UserRole.DRIVER) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Driver not found");
        }
        if (driver.getStatus() != UserStatus.ACTIVE
                || driver.getDriverApprovalStatus() != DriverApprovalStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT, "Only an approved active driver can be assigned");
        }
        takeDriverFromUnstartedTrips(actor, driver.getId(), null);
        takeVehicleFromUnstartedTrips(actor, vehicle.getId(), null);

        List<Shipment> shipments = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (UUID shipmentId : request.shipmentIds()) {
            if (!seen.add(shipmentId)) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Each shipment can only be added once");
            }
            Shipment shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment not found"));
            if (shipment.getStatus() != ShipmentStatus.READY || shipment.getTrip() != null) {
                throw new ApiException(ErrorCode.CONFLICT, "Shipment is not available for a trip");
            }
            shipments.add(shipment);
        }

        Shipment first = shipments.get(0);
        Trip trip = new Trip();
        trip.setOrganization(vehicle.getOrganization());
        trip.setTripType(TripType.DELIVERY);
        trip.setTripNumber("TRIP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        trip.setStatus(TripStatus.SCHEDULED);
        trip.setRider(driver);
        trip.setVehicle(vehicle);
        trip.setOriginName(first.getPickupLocation());
        trip.setOriginAddress(first.getPickupLocation());
        trip.setOriginLat(first.getPickupLat());
        trip.setOriginLng(first.getPickupLng());
        trip.setScheduledStartLabel(request.plannedStart());
        trip.setTotalDistanceKm(request.distanceKm());
        int sequence = 1;
        for (Shipment shipment : shipments) {
            TripStop stop = new TripStop();
            stop.setSequence(sequence++);
            stop.setStatus(StopStatus.PENDING);
            stop.setLocationName(shipment.getDeliveryLocation());
            stop.setLocationAddress(shipment.getDeliveryLocation());
            stop.setLocationLat(shipment.getDeliveryLat());
            stop.setLocationLng(shipment.getDeliveryLng());
            if (shipment.getDeliveryWindowStart() != null) {
                stop.setEtaLabel(shipment.getDeliveryWindowStart().toString());
            }
            trip.addStop(stop);
        }

        resolvePinsAndRoute(trip);
        Trip saved = tripRepository.save(trip);
        for (Shipment shipment : shipments) {
            shipment.setTrip(saved);
            shipment.setStatus(ShipmentStatus.ASSIGNED);
            shipmentRepository.save(shipment);
        }
        String note = request.notes() == null || request.notes().isBlank()
                ? "Trip created" : request.notes().trim();
        recordStatus(saved, null, TripStatus.SCHEDULED, actor, note);
        auditDelivery(actor, saved, "TRIP_CREATED", "Trip " + saved.getTripNumber() + " created", true);
        auditDelivery(actor, saved, "DRIVER_ASSIGNED",
                driver.getFullName() + " assigned to trip " + saved.getTripNumber(), true);
        return TripResponse.from(saved, aggregateItems(saved));
    }

    @Transactional
    public TripResponse createManufacturerShipmentTrip(AuthenticatedUser actor,
                                                        ManufacturerShipmentTripRequest request) {
        UUID organizationId = requireOrganization(actor);
        if (actor.role() != UserRole.MANUFACTURER_ADMIN && actor.role() != UserRole.MANUFACTURER_STAFF) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only manufacturer staff can dispatch manufacturer shipments");
        }
        Vehicle vehicle = vehicleRepository.findByIdAndOrganizationForUpdate(request.vehicleId(), organizationId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Vehicle not found"));
        if (vehicle.getStatus() != VehicleStatus.ACTIVE) {
            throw new ApiException(ErrorCode.CONFLICT, "Only an active vehicle can be assigned");
        }
        User driver = userRepository.findByIdForUpdate(request.driverId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Driver not found"));
        if (driver.getRole() != UserRole.DRIVER || driver.getOrganization() == null
                || !organizationId.equals(driver.getOrganization().getId())
                || driver.getStatus() != UserStatus.ACTIVE
                || driver.getDriverApprovalStatus() != DriverApprovalStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT, "Driver must be approved, active and belong to this manufacturer");
        }
        takeDriverFromUnstartedTrips(actor, driver.getId(), null);
        takeVehicleFromUnstartedTrips(actor, vehicle.getId(), null);
        Set<UUID> uniqueIds = new HashSet<>();
        List<PurchaseOrderShipmentGroup> groups = new ArrayList<>();
        for (UUID groupId : request.manufacturerShipmentGroupIds()) {
            if (!uniqueIds.add(groupId)) throw new ApiException(ErrorCode.BAD_REQUEST, "Duplicate shipment group");
            purchaseOrderShipmentGroupRepository.findByIdForUpdate(groupId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
            PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository.findWithDetails(groupId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
            if (!organizationId.equals(group.getManufacturerOrganization().getId())) {
                throw new ApiException(ErrorCode.ACCESS_DENIED, "Shipment group belongs to another manufacturer");
            }
            if (group.getStatus() != ManufacturerShipmentStatus.CREATED || group.getTrip() != null
                    || group.getShipments().isEmpty()) {
                throw new ApiException(ErrorCode.CONFLICT, "Shipment group is not eligible for trip assignment");
            }
            groups.add(group);
        }
        Warehouse origin = groups.get(0).getOriginWarehouse();
        if (groups.stream().anyMatch(g -> !origin.getId().equals(g.getOriginWarehouse().getId()))) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Trip shipment groups must share one origin warehouse");
        }
        Organization organization = groups.get(0).getManufacturerOrganization();
        Trip trip = new Trip();
        trip.setOrganization(organization);
        trip.setTripType(TripType.DELIVERY);
        trip.setTripNumber("TRIP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        trip.setStatus(TripStatus.SCHEDULED);
        trip.setRider(driver);
        trip.setVehicle(vehicle);
        trip.setOriginName(origin.getName());
        trip.setOriginAddress(origin.getAddress());
        trip.setOriginLat(origin.getLatitude());
        trip.setOriginLng(origin.getLongitude());
        trip.setScheduledStartLabel(request.plannedStart());
        int sequence = 1;
        for (PurchaseOrderShipmentGroup group : groups) {
            Warehouse destination = group.getDestinationWarehouse();
            TripStop stop = new TripStop();
            stop.setSequence(sequence++);
            stop.setStatus(StopStatus.PENDING);
            stop.setPurchaseOrderShipmentGroup(group);
            stop.setLocationName(destination.getName());
            stop.setLocationAddress(destination.getAddress());
            stop.setLocationLat(destination.getLatitude());
            stop.setLocationLng(destination.getLongitude());
            trip.addStop(stop);
        }
        resolvePinsAndRoute(trip);
        Trip saved = tripRepository.save(trip);
        for (PurchaseOrderShipmentGroup group : groups) {
            group.setTrip(saved);
            group.setStatus(ManufacturerShipmentStatus.TRIP_ASSIGNED);
            purchaseOrderShipmentGroupRepository.save(group);
        }
        recordStatus(saved, null, TripStatus.SCHEDULED, actor,
                request.notes() == null || request.notes().isBlank() ? "Manufacturer shipment trip created" : request.notes().trim());
        auditDelivery(actor, saved, "TRIP_CREATED", "Trip " + saved.getTripNumber() + " created", true);
        auditDelivery(actor, saved, "DRIVER_ASSIGNED",
                driver.getFullName() + " assigned to trip " + saved.getTripNumber(), true);
        return TripResponse.from(saved, aggregateItems(saved));
    }

    @Transactional
    public TripResponse assignRider(AuthenticatedUser actor, UUID tripId, UUID riderId) {
        return assignRider(actor, tripId, riderId, null, false);
    }

    @Transactional
    public TripResponse assignRider(AuthenticatedUser actor, UUID tripId, UUID riderId, UUID vehicleId) {
        return assignRider(actor, tripId, riderId, vehicleId, false);
    }

    @Transactional
    public TripResponse assignRider(AuthenticatedUser actor, UUID tripId, UUID riderId,
                                    UUID vehicleId, boolean clearVehicle) {
        if (clearVehicle && vehicleId != null) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "vehicleId must be omitted when clearVehicle is true");
        }
        Trip trip = actor != null && actor.role() == UserRole.SUPER_ADMIN
                ? tripRepository.findByIdForUpdate(tripId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"))
                : getOrganizationTripForUpdate(actor, tripId);
        User rider = userRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Rider not found"));
        boolean platformDriver = rider.getOrganization() == null;
        boolean sameOrganization = !platformDriver
                && trip.getOrganization().getId().equals(rider.getOrganization().getId());
        boolean superAdmin = actor != null && actor.role() == UserRole.SUPER_ADMIN;
        if (rider.getRole() != UserRole.DRIVER || (!superAdmin && !platformDriver && !sameOrganization)) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Rider is not valid for this organization");
        }
        if (platformDriver && !superAdmin) {
            boolean employer = actor != null && actor.organizationId() != null
                    && trip.getOrganization().getId().equals(actor.organizationId())
                    && (actor.role() == UserRole.DISTRIBUTOR_ADMIN
                    || actor.role() == UserRole.DISTRIBUTOR_STAFF
                    || actor.role() == UserRole.MANUFACTURER_ADMIN
                    || actor.role() == UserRole.MANUFACTURER_STAFF);
            if (!employer) {
                throw new ApiException(ErrorCode.ACCESS_DENIED,
                        "Only the organization or a super admin can hire a MyDistro driver");
            }
            if (userRepository.countApprovedDrivers(trip.getOrganization().getId()) > 0) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "This organization has its own drivers, so a MyDistro driver cannot be hired");
            }
        }
        if (rider.getStatus() != UserStatus.ACTIVE
                || rider.getDriverApprovalStatus() != DriverApprovalStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Only an approved active driver can be assigned");
        }
        boolean sameRider = trip.getRider() != null && riderId.equals(trip.getRider().getId());
        boolean platformVehicle = platformDriver && superAdmin && vehicleId != null && sameRider;
        if (platformVehicle) {
            if (trip.getStatus() != TripStatus.SCHEDULED
                    && trip.getStatus() != TripStatus.ONGOING
                    && trip.getStatus() != TripStatus.DELAYED) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "The vehicle can only be assigned before the trip is finished");
            }
        } else if (trip.getStatus() != TripStatus.SCHEDULED) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "A driver can only be changed before the trip starts");
        }
        if (!platformVehicle) {
            takeDriverFromUnstartedTrips(actor, riderId, tripId);
        }
        if (vehicleId != null) {
            if (platformDriver && !superAdmin) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "A super admin assigns the vehicle for a hired MyDistro driver");
            }
            Vehicle vehicle = platformDriver
                    ? vehicleRepository.findByIdForUpdate(vehicleId)
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Vehicle not found"))
                    : vehicleRepository.findByIdAndOrganizationForUpdate(
                            vehicleId, trip.getOrganization().getId())
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Vehicle not found"));
            if (vehicle.getStatus() != VehicleStatus.ACTIVE) {
                throw new ApiException(ErrorCode.CONFLICT, "Only an active vehicle can be assigned");
            }
            takeVehicleFromUnstartedTrips(actor, vehicleId, tripId);
            trip.setVehicle(vehicle);
        } else if (clearVehicle) {
            trip.setVehicle(null);
        }
        trip.setRider(rider);
        if (!sameRider && platformDriver && customerOrderReconciliationService != null && trip.getStops() != null) {
            for (TripStop stop : trip.getStops()) {
                if (stop.getOrder() != null) {
                    customerOrderReconciliationService.allocateDelivery(stop.getOrder().getId(), rider);
                }
            }
        }
        Trip saved = tripRepository.save(trip);
        String driverName = rider.getFullName() == null ? "Driver" : rider.getFullName();
        auditDelivery(actor, saved, "DRIVER_ASSIGNED",
                driverName + " assigned to trip " + saved.getTripNumber(), true);
        if (!sameRider && platformDriver) {
            notifySuperAdminsOfHire(saved, rider);
        }
        if (platformDriver && superAdmin && vehicleId != null && saved.getStatus() == TripStatus.SCHEDULED) {
            return dispatch(actor, saved.getId());
        }
        return TripResponse.from(saved, aggregateItems(saved));
    }

    private void notifySuperAdminsOfHire(Trip trip, User rider) {
        NotificationService notificationService = optionalNotificationService();
        if (notificationService == null) {
            return;
        }
        String driverName = rider.getFullName() == null || rider.getFullName().isBlank()
                ? "A MyDistro driver" : rider.getFullName();
        String organization = trip.getOrganization() == null || trip.getOrganization().getName() == null
                ? "A distributor" : trip.getOrganization().getName();
        String message = organization + " hired " + driverName + " for " + trip.getTripNumber()
                + ". Assign an active vehicle. The trip is dispatched when the vehicle is saved,"
                + " and the customer and driver then see it.";
        for (User admin : userRepository.findByRole(UserRole.SUPER_ADMIN)) {
            if (admin.getStatus() != UserStatus.ACTIVE) {
                continue;
            }
            notificationService.create(admin, "Assign a vehicle to " + driverName, message,
                    NotificationType.DELIVERY, NotificationPriority.HIGH, trip.getId(), "HIRED_DRIVER_TRIP");
        }
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void deleteUnstarted(AuthenticatedUser actor, UUID tripId) {
        requireSuperAdmin(actor);
        Trip trip = tripRepository.findByIdForUpdate(tripId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
        removeUnstartedTrip(trip);
    }

    @Transactional
    public int deleteAllUnstarted(AuthenticatedUser actor) {
        requireSuperAdmin(actor);
        List<Trip> scheduled = tripRepository.findByStatus(TripStatus.SCHEDULED);
        int deleted = 0;
        for (Trip trip : scheduled) {
            Trip locked = tripRepository.findByIdForUpdate(trip.getId()).orElse(null);
            if (locked != null && locked.getStatus() == TripStatus.SCHEDULED) {
                removeUnstartedTrip(locked);
                deleted++;
            }
        }
        return deleted;
    }

    private void removeUnstartedTrip(Trip trip) {
        if (trip.getStatus() != TripStatus.SCHEDULED) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Only a trip that has not started can be deleted");
        }
        for (Shipment shipment : shipmentRepository.findByTrip_Id(trip.getId())) {
            if (shipment.getStatus() == ShipmentStatus.IN_TRANSIT
                    || shipment.getStatus() == ShipmentStatus.DELIVERED) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "This trip has a shipment that is already moving or delivered");
            }
            if (shipment.getStatus() == ShipmentStatus.ASSIGNED) {
                shipment.setStatus(ShipmentStatus.READY);
            }
            shipment.setTrip(null);
            shipmentRepository.saveAndFlush(shipment);
        }
        releaseManufacturerShipmentGroups(trip, true);
        tripStatusHistoryRepository.deleteByTrip_Id(trip.getId());
        locationPingRepository.deleteByTrip_Id(trip.getId());
        sharedLoadRepository.deleteByTripId(trip.getId());
        tripRepository.delete(trip);
    }

    private void takeDriverFromUnstartedTrips(AuthenticatedUser actor, UUID driverId, UUID exceptTripId) {
        List<TripStatus> started = List.of(TripStatus.ONGOING, TripStatus.DELAYED);
        if (tripRepository.existsByRider_IdAndStatusIn(driverId, started)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This driver is on a trip that has already started");
        }
        List<Trip> scheduled = tripRepository.findByRiderIdAndStatusIn(driverId, List.of(TripStatus.SCHEDULED))
                .stream()
                .filter(trip -> exceptTripId == null || !exceptTripId.equals(trip.getId()))
                .toList();
        if (scheduled.isEmpty()) {
            return;
        }
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This driver is already on another trip. Dispatch or finish that trip before assigning them again");
        }
        for (Trip other : scheduled) {
            Trip locked = tripRepository.findByIdForUpdate(other.getId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
            if (locked.getStatus() == TripStatus.SCHEDULED) {
                locked.setRider(null);
                tripRepository.save(locked);
            }
        }
    }

    private void takeVehicleFromUnstartedTrips(AuthenticatedUser actor, UUID vehicleId, UUID exceptTripId) {
        List<TripStatus> started = List.of(TripStatus.ONGOING, TripStatus.DELAYED);
        if (tripRepository.existsByVehicle_IdAndStatusIn(vehicleId, started)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This vehicle is on a trip that has already started");
        }
        List<Trip> scheduled = tripRepository.findByVehicle_IdAndStatusIn(vehicleId, List.of(TripStatus.SCHEDULED))
                .stream()
                .filter(trip -> exceptTripId == null || !exceptTripId.equals(trip.getId()))
                .toList();
        if (scheduled.isEmpty()) {
            return;
        }
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "The vehicle is already assigned to another active trip");
        }
        for (Trip other : scheduled) {
            Trip locked = tripRepository.findByIdForUpdate(other.getId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
            if (locked.getStatus() == TripStatus.SCHEDULED) {
                locked.setVehicle(null);
                tripRepository.save(locked);
            }
        }
    }

    private void requireSuperAdmin(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only a super admin can delete a trip that has not started");
        }
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TripResponse confirmStopDelivery(AuthenticatedUser actor, UUID tripId, UUID stopId,
                                            ConfirmStopRequest request) {
        Trip trip = getAssignedTrip(actor, tripId);
        TripStop stop = trip.getStops().stream()
                .filter(s -> stopId.equals(s.getId()))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Stop not found in this trip"));
        if (stop.getStatus() != StopStatus.IN_PROGRESS) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Only the active stop can be completed");
        }
        if (stop.getOrder() != null) {
            if (stop.getOrder().getStatus() != OrderStatus.IN_TRANSIT) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Order is not in transit");
            }
            otpService.verifyDelivery(stop, request.otp());
            orderService.updateOrderStatus(stop.getOrder().getId(), actor.userId(),
                    new OrderStatusUpdate(OrderStatus.DELIVERED, "Delivery confirmed by customer OTP"));
            shipmentService.recordOrderDelivered(stop.getOrder().getId(), actor);
            sendDeliveryConfirmation(stop.getOrder());
        } else if (stop.getPurchaseOrderShipmentGroup() != null) {
            confirmManufacturerDelivery(actor, stop, request.otp());
        } else {
            throw new ApiException(ErrorCode.BAD_REQUEST, "This stop has no delivery to confirm");
        }

        return TripResponse.from(completeConfirmedStop(trip, stop), aggregateItems(trip));
    }

    @Transactional
    public DeliveryOtpResponse issueDeliveryOtp(UUID customerId, UUID tripId, UUID stopId) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
        TripStop stop = trip.getStops().stream()
                .filter(candidate -> stopId.equals(candidate.getId()))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Stop not found in this trip"));
        if (stop.getOrder() == null || stop.getOrder().getCustomer() == null
                || !customerId.equals(stop.getOrder().getCustomer().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        if (trip.getStatus() == TripStatus.COMPLETED || trip.getStatus() == TripStatus.CANCELLED) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Delivery OTPs are unavailable for closed trips");
        }
        if (stop.getStatus() != StopStatus.IN_PROGRESS) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Delivery OTPs are only available for the active stop");
        }
        if (stop.getOrder().getStatus() != OrderStatus.IN_TRANSIT) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Order is not in transit");
        }
        return otpService.issueDelivery(stop.getOrder().getCustomer(), stop);
    }

    @Transactional
    public LocationPingResponse recordLocation(AuthenticatedUser actor, UUID tripId,
                                               LocationPingRequest request) {
        Trip trip = getAssignedTrip(actor, tripId);
        if (trip.getStatus() == TripStatus.COMPLETED || trip.getStatus() == TripStatus.CANCELLED) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Location cannot be recorded for a closed trip");
        }
        TripLocationPing ping = new TripLocationPing();
        ping.setTrip(trip);
        ping.setLat(request.lat());
        ping.setLng(request.lng());
        LocationPingResponse response = LocationPingResponse.from(locationPingRepository.save(ping));
        riderProfileRepository.findById(actor.userId()).ifPresent(profile -> {
            profile.setCurrentLat(request.lat());
            profile.setCurrentLng(request.lng());
            profile.setLastLocationAt(java.time.OffsetDateTime.now());
            riderProfileRepository.save(profile);
        });
        messagingTemplate.convertAndSend("/topic/trips/" + tripId + "/location", response);
        return response;
    }

    @Transactional(readOnly = true)
    public List<LocationPingResponse> locationHistory(AuthenticatedUser actor, UUID tripId) {
        if (!tripAccessService.canAccess(actor, tripId)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return locationPingRepository.findByTripIdOrderByRecordedAtDesc(tripId)
                .stream().map(LocationPingResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public Page<TripResponse> list(AuthenticatedUser actor, Pageable pageable) {
        return list(actor, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<TripResponse> list(AuthenticatedUser actor, TripStatus status, Pageable pageable) {
        if (actor == null || actor.role() == null) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        return switch (actor.role()) {
            case SUPER_ADMIN -> (status == null ? tripRepository.findAll(pageable)
                    : tripRepository.findByStatus(status, pageable))
                    .map(trip -> TripResponse.from(trip, aggregateItems(trip)));
            case DRIVER -> (status == null ? tripRepository.findByRiderId(actor.userId(), pageable)
                    : tripRepository.findByRiderIdAndStatus(actor.userId(), status, pageable))
                    .map(trip -> TripResponse.from(trip, aggregateItems(trip)));
            case CUSTOMER -> tripRepository.findByCustomerId(actor.userId(), status, pageable)
                    .map(trip -> customerResponse(trip, actor.userId()));
            case MANUFACTURER_ADMIN, MANUFACTURER_STAFF,
                    DISTRIBUTOR_ADMIN, DISTRIBUTOR_STAFF -> {
                if (actor.organizationId() == null) throw new ApiException(ErrorCode.ACCESS_DENIED);
                yield (status == null
                        ? tripRepository.findByOrganization_Id(actor.organizationId(), pageable)
                        : tripRepository.findByOrganization_IdAndStatus(actor.organizationId(), status, pageable))
                        .map(trip -> TripResponse.from(trip, aggregateItems(trip)));
            }
        };
    }

    @Transactional
    public TripStopResponse updateStopStatus(AuthenticatedUser actor, UUID tripId, UUID stopId,
                                             StopStatus requestedStatus) {
        Trip trip;
        if (actor != null && actor.role() == UserRole.DRIVER) {
            trip = tripRepository.findByIdAndRiderForUpdate(tripId, actor.userId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Assigned trip not found"));
        } else if (actor != null && (actor.role() == UserRole.MANUFACTURER_ADMIN
                || actor.role() == UserRole.MANUFACTURER_STAFF
                || actor.role() == UserRole.DISTRIBUTOR_ADMIN
                || actor.role() == UserRole.DISTRIBUTOR_STAFF)) {
            trip = getOrganizationTripForUpdate(actor, tripId);
        } else {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        TripStop stop = trip.getStops().stream().filter(candidate -> stopId.equals(candidate.getId()))
                .findFirst().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Stop not found in this trip"));
        if (trip.getStatus() != TripStatus.ONGOING
                || requestedStatus != StopStatus.IN_PROGRESS || stop.getStatus() != StopStatus.PENDING
                || trip.getStops().stream().anyMatch(candidate -> candidate.getStatus() == StopStatus.IN_PROGRESS)
                || trip.getStops().stream().anyMatch(candidate -> candidate.getSequence() < stop.getSequence()
                && candidate.getStatus() != StopStatus.COMPLETED)) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Only the next pending stop on an ongoing trip can be started; delivery completion requires OTP confirmation");
        }
        stop.setStatus(StopStatus.IN_PROGRESS);
        tripRepository.save(trip);
        return new TripStopResponse(stop.getId().toString(), stop.getSequence(),
                new TripLocation(stop.getLocationName(), stop.getLocationAddress(),
                        stop.getLocationLat(), stop.getLocationLng()), stop.getStatus(),
                stop.getEtaLabel(), stop.getDistanceFromPreviousKm(),
                stop.getOrder() == null ? null : stop.getOrder().getOrderNumber(),
                stop.getContactName(), stop.getContactPhone(),
                stop.getPurchaseOrderShipmentGroup() == null ? null
                        : stop.getPurchaseOrderShipmentGroup().getId(),
                stop.getPurchaseOrderShipmentGroup() == null ? null
                        : stop.getPurchaseOrderShipmentGroup().getShipmentReference(),
                stop.getPurchaseOrderShipmentGroup() == null ? List.of()
                        : stop.getPurchaseOrderShipmentGroup().getShipments().stream()
                            .map(shipment -> shipment.getPurchaseOrder().getPurchaseOrderNumber()).toList(),
                stop.getPurchaseOrderShipmentGroup() == null ? List.of()
                        : stop.getPurchaseOrderShipmentGroup().getShipments().stream()
                            .map(shipment -> shipment.getPurchaseOrder().getId()).toList());
    }

    @Transactional(readOnly = true)
    public TripResponse get(AuthenticatedUser actor, UUID tripId) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
        if (actor == null || actor.role() == null) throw new ApiException(ErrorCode.UNAUTHENTICATED);
        boolean allowed = actor.role() == UserRole.SUPER_ADMIN
                || tripAccessService.canAccess(actor, tripId);
        if (!allowed) throw new ApiException(ErrorCode.ACCESS_DENIED);
        return actor.role() == UserRole.CUSTOMER
                ? customerResponse(trip, actor.userId())
                : TripResponse.from(trip, aggregateItems(trip));
    }

    @Transactional
    public TripResponse updateStatus(AuthenticatedUser actor, UUID tripId, TripStatus requested,
                                     String note) {
        Trip trip = getOrganizationTripForUpdate(actor, tripId);
        if (!isAllowedTransition(trip.getStatus(), requested)) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Trip cannot transition from " + trip.getStatus() + " to " + requested);
        }
        if (requested == TripStatus.COMPLETED && !allStopsCompleted(trip)) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "A trip can only be completed after all stops are completed");
        }
        TripStatus previous = trip.getStatus();
        trip.setStatus(requested);
        Trip saved = tripRepository.save(trip);
        if (requested == TripStatus.COMPLETED || requested == TripStatus.CANCELLED) {
            releaseFleet(saved);
        }
        if (requested == TripStatus.CANCELLED) {
            if (previous == TripStatus.SCHEDULED) releaseManufacturerShipmentGroups(saved, false);
            for (Shipment shipment : shipmentRepository.findByTrip_Id(saved.getId())) {
                if (shipment.getStatus() == ShipmentStatus.ASSIGNED) {
                    shipment.setTrip(null);
                    shipment.setStatus(ShipmentStatus.READY);
                    shipmentRepository.save(shipment);
                }
            }
        }
        recordStatus(saved, previous, requested, actor,
                note == null || note.isBlank() ? "Trip status updated" : note.trim());
        return TripResponse.from(saved, aggregateItems(saved));
    }

    private void releaseManufacturerShipmentGroups(Trip trip, boolean deletingTrip) {
        for (PurchaseOrderShipmentGroup group : purchaseOrderShipmentGroupRepository
                .findByTrip_IdForUpdate(trip.getId())) {
            if (group.getStatus() == ManufacturerShipmentStatus.IN_TRANSIT
                    || group.getStatus() == ManufacturerShipmentStatus.DELIVERED
                    || group.getStatus() == ManufacturerShipmentStatus.RECEIVED) {
                if (deletingTrip) {
                    throw new ApiException(ErrorCode.CONFLICT,
                            "A trip with a moving or completed manufacturer shipment cannot be deleted");
                }
                continue;
            }
            if (group.getStatus() == ManufacturerShipmentStatus.TRIP_ASSIGNED) {
                group.setStatus(ManufacturerShipmentStatus.CREATED);
            }
            group.setTrip(null);
            group.setDispatchedAt(null);
            purchaseOrderShipmentGroupRepository.save(group);
        }
    }

    @Transactional
    public TripResponse dispatch(AuthenticatedUser actor, UUID tripId) {
        Trip trip = getOrganizationTripForUpdate(actor, tripId);
        if (trip.getStatus() != TripStatus.SCHEDULED) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Only a scheduled trip can be dispatched");
        }
        boolean platformDriver = trip.getRider() != null && trip.getRider().getOrganization() == null;
        if (trip.getRider() == null || (trip.getVehicle() == null && !platformDriver)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Assign an approved driver and active vehicle before dispatch");
        }
        if (trip.getStops() == null || trip.getStops().isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "A trip needs at least one stop before dispatch");
        }
        if (trip.getTripType() == TripType.DELIVERY) {
            // Standalone freight shipments are linked on shipment.trip; their stops
            // do not carry a customer order or manufacturer shipment group.
            List<Shipment> freightShipments = shipmentRepository.findByTrip_Id(trip.getId());
            boolean hasFreightShipments = !freightShipments.isEmpty();
            for (TripStop stop : trip.getStops()) {
                if (stop.getPurchaseOrderShipmentGroup() != null) {
                    PurchaseOrderShipmentGroup group = stop.getPurchaseOrderShipmentGroup();
                    if (group.getStatus() != ManufacturerShipmentStatus.TRIP_ASSIGNED
                            || !trip.getOrganization().getId().equals(group.getManufacturerOrganization().getId())) {
                        throw new ApiException(ErrorCode.CONFLICT, "Manufacturer shipment group is not assigned to this trip");
                    }
                    for (PurchaseOrderShipment consignment : group.getShipments()) {
                        purchaseOrderShipmentService.updateStatus(actor, consignment.getId(),
                                new ShipmentStatusRequest(PurchaseOrderShipmentStatus.IN_TRANSIT,
                                        "Dispatched on trip " + trip.getTripNumber()));
                    }
                    group.setStatus(ManufacturerShipmentStatus.IN_TRANSIT);
                    group.setDispatchedAt(java.time.OffsetDateTime.now());
                    purchaseOrderShipmentGroupRepository.save(group);
                    PurchaseOrderShipmentGroup detailed = purchaseOrderShipmentGroupRepository
                            .findForDeliveryCode(group.getId()).orElse(group);
                    issueManufacturerDeliveryCode(stop, detailed);
                    continue;
                }
                if (stop.getOrder() != null) {
                    if (customerOrderReconciliationService != null) {
                        customerOrderReconciliationService.allocateDelivery(stop.getOrder().getId(), trip.getRider());
                    }
                    orderService.dispatchFromTrip(actor, stop.getOrder().getId());
                    shipmentService.updateOrderDispatched(stop.getOrder().getId(), trip.getId(), actor);
                    otpService.issueDelivery(stop.getOrder().getCustomer(), stop, stop.getOrder().getOrderNumber());
                    continue;
                }
                if (!hasFreightShipments) {
                    throw new ApiException(ErrorCode.CONFLICT,
                            "Every delivery trip stop must reference a customer order");
                }
            }
            for (Shipment shipment : freightShipments) {
                if (shipment.getStatus() == ShipmentStatus.ASSIGNED) {
                    shipment.setStatus(ShipmentStatus.IN_TRANSIT);
                    shipmentRepository.save(shipment);
                }
            }
        }
        TripStatus previous = trip.getStatus();
        trip.setStatus(TripStatus.ONGOING);
        occupyFleet(trip);
        trip.getStops().stream()
                .filter(stop -> stop.getStatus() == StopStatus.PENDING)
                .min(java.util.Comparator.comparingInt(TripStop::getSequence))
                .ifPresent(stop -> stop.setStatus(StopStatus.IN_PROGRESS));
        Trip saved = tripRepository.save(trip);
        recordStatus(saved, previous, TripStatus.ONGOING, actor, "Trip dispatched");
        return TripResponse.from(saved, aggregateItems(saved));
    }

    /**
     * Builds one customer delivery, assigns the crew, and dispatches it.
     * The order must already be packed and awaiting dispatch.
     */
    @Transactional
    public TripResponse dispatchCustomerDelivery(AuthenticatedUser actor, UUID orderId,
                                                 UUID driverId, UUID vehicleId) {
        requireDemoDispatcher(actor);
        Order order = orderRepository.findByIdWithItemsForUpdate(orderId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found"));
        if (order.getStatus() != OrderStatus.AWAITING_DISPATCH) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Pick and pack the order before dispatch. Current status: " + order.getStatus());
        }
        if (order.getOrganization() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Order has no distributor");
        }
        if (order.getOrderItems() == null || order.getOrderItems().isEmpty()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Order has no items");
        }

        StockItem stock = order.getOrderItems().get(0).getStockItem();
        Warehouse warehouse = stock == null ? null : stock.getWarehouse();
        String originName = warehouse != null && warehouse.getName() != null && !warehouse.getName().isBlank()
                ? warehouse.getName()
                : order.getOrganization().getName();
        String originAddress = warehouse != null && warehouse.getAddress() != null && !warehouse.getAddress().isBlank()
                ? warehouse.getAddress()
                : originName;
        double originLat = coordinate(warehouse == null ? null : warehouse.getLatitude(), -1.2921);
        double originLng = coordinate(warehouse == null ? null : warehouse.getLongitude(), 36.8219);
        if (originLat == 0.0 && originLng == 0.0) {
            originLat = -1.2921;
            originLng = 36.8219;
        }
        double dropLat = coordinate(order.getDeliveryLat(), originLat + 0.02);
        double dropLng = coordinate(order.getDeliveryLng(), originLng + 0.02);
        if (dropLat == 0.0 && dropLng == 0.0) {
            dropLat = -1.2864;
            dropLng = 36.8172;
        }

        Trip trip = new Trip();
        trip.setOrganization(order.getOrganization());
        trip.setTripType(TripType.DELIVERY);
        trip.setTripNumber("TRIP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        trip.setStatus(TripStatus.SCHEDULED);
        trip.setOriginName(originName == null || originName.isBlank() ? "Warehouse" : originName);
        trip.setOriginAddress(originAddress == null || originAddress.isBlank() ? "Warehouse" : originAddress);
        trip.setOriginLat(originLat);
        trip.setOriginLng(originLng);
        trip.setScheduledStartLabel("Now");
        trip.setTotalDistanceKm(5);

        User customer = order.getCustomer();
        TripStop stop = new TripStop();
        stop.setSequence(1);
        stop.setStatus(StopStatus.IN_PROGRESS);
        stop.setLocationName("Customer");
        stop.setLocationAddress(order.getDeliveryAddress() == null || order.getDeliveryAddress().isBlank()
                ? "Delivery address" : order.getDeliveryAddress());
        stop.setLocationLat(dropLat);
        stop.setLocationLng(dropLng);
        stop.setEtaLabel("Arriving");
        stop.setDistanceFromPreviousKm(5);
        stop.setContactName(customer == null || customer.getFullName() == null ? "Customer" : customer.getFullName());
        stop.setContactPhone(customer == null ? null : customer.getPhoneNumber());
        stop.setOrder(order);
        trip.addStop(stop);

        Trip saved = tripRepository.saveAndFlush(trip);
        recordStatus(saved, null, TripStatus.SCHEDULED, actor, "Customer delivery prepared for dispatch");
        assignCustomerDeliveryCrew(actor, saved, driverId, vehicleId);
        tripRepository.saveAndFlush(saved);
        return dispatch(actor, saved.getId());
    }

    /** Assigns crew and dispatches a customer delivery that was created but not started. */
    @Transactional
    public TripResponse dispatchExistingCustomerDelivery(AuthenticatedUser actor, UUID tripId,
                                                         UUID driverId, UUID vehicleId) {
        requireDemoDispatcher(actor);
        Trip trip = getOrganizationTripForUpdate(actor, tripId);
        if (trip.getStatus() == TripStatus.ONGOING || trip.getStatus() == TripStatus.DELAYED) {
            return TripResponse.from(trip, aggregateItems(trip));
        }
        if (trip.getStatus() != TripStatus.SCHEDULED) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This delivery can no longer be dispatched");
        }
        assignCustomerDeliveryCrew(actor, trip, driverId, vehicleId);
        tripRepository.saveAndFlush(trip);
        return dispatch(actor, tripId);
    }

    private void requireDemoDispatcher(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only a super admin can dispatch a customer delivery from here");
        }
    }

    private void assignCustomerDeliveryCrew(AuthenticatedUser actor, Trip trip, UUID driverId, UUID vehicleId) {
        User driver = userRepository.findByIdForUpdate(driverId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Driver not found"));
        if (driver.getRole() != UserRole.DRIVER
                || driver.getStatus() != UserStatus.ACTIVE
                || driver.getDriverApprovalStatus() != DriverApprovalStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT, "Only an approved active driver can be assigned");
        }
        Vehicle vehicle = vehicleRepository.findByIdForUpdate(vehicleId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Vehicle not found"));
        if (vehicle.getStatus() != VehicleStatus.ACTIVE) {
            throw new ApiException(ErrorCode.CONFLICT, "Only an active vehicle can be assigned");
        }
        takeDriverFromUnstartedTrips(actor, driverId, trip.getId());
        takeVehicleFromUnstartedTrips(actor, vehicleId, trip.getId());
        trip.setRider(driver);
        trip.setVehicle(vehicle);
    }

    private static double coordinate(Double value, double fallback) {
        return value == null ? fallback : value;
    }

    private void sendDeliveryConfirmation(Order order) {
        if (order.getDeliveryEmailSentAt() != null) return;
        order.setDeliveryEmailStatus("PENDING");
        try {
            String recipient = order.getCustomer().getEmail();
            if (recipient == null || recipient.isBlank()) {
                throw new IllegalStateException("Recipient email is not available");
            }
            String subject = "Your LogiFlow Order Has Arrived";
            String body = "Your order has arrived at its destination and has been successfully handed over.\n"
                    + "Order reference: " + order.getOrderNumber() + "\n"
                    + "Delivery address: " + (order.getDeliveryAddress() == null ? "Not specified" : order.getDeliveryAddress())
                    + "\nThank you for using LogiFlow.";
            emailProviderClient.send(recipient, subject, body);
            order.setDeliveryEmailStatus("SENT");
            order.setDeliveryEmailSentAt(java.time.OffsetDateTime.now());
            order.setDeliveryEmailError(null);
        } catch (Exception ex) {
            order.setDeliveryEmailStatus("FAILED");
            order.setDeliveryEmailError(ex.getMessage() == null ? "Email delivery failed" : ex.getMessage());
            log.warn("Delivery confirmation email failed for order {}", order.getOrderNumber());
        }
    }

    @Transactional(readOnly = true)
    public List<LocationPingResponse> tracking(AuthenticatedUser actor, UUID tripId) {
        return locationHistory(actor, tripId);
    }

    @Transactional
    public TripOperationalActionResponse operationalAction(
            AuthenticatedUser actor, UUID tripId, TripOperationalActionRequest request) {
        Trip trip = getOrganizationTripForUpdate(actor, tripId);
        TripOperationalActionType action = request.action();
        if (action == null) throw new ApiException(ErrorCode.BAD_REQUEST, "Action is required");
        String note = request.note() == null ? "" : request.note().trim();
        if (note.isBlank()) throw new ApiException(ErrorCode.BAD_REQUEST, "Action note is required");
        if (actor.role() == UserRole.DRIVER) {
            if (trip.getRider() == null || !actor.userId().equals(trip.getRider().getId())
                    || (action != TripOperationalActionType.REPORT_DELAY
                    && action != TripOperationalActionType.REROUTE)) {
                throw new ApiException(ErrorCode.ACCESS_DENIED);
            }
        } else if (actor.role() != UserRole.MANUFACTURER_ADMIN
                && actor.role() != UserRole.MANUFACTURER_STAFF
                && actor.role() != UserRole.DISTRIBUTOR_ADMIN
                && actor.role() != UserRole.DISTRIBUTOR_STAFF) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }

        TripStatus previous = trip.getStatus();
        switch (action) {
            case REPORT_DELAY -> {
                if (trip.getStatus() == TripStatus.COMPLETED || trip.getStatus() == TripStatus.CANCELLED) {
                    throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                            "A closed trip cannot be marked delayed");
                }
                trip.setStatus(TripStatus.DELAYED);
            }
            case RESUME -> {
                if (trip.getStatus() != TripStatus.DELAYED) {
                    throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                            "Only a delayed trip can be resumed");
                }
                trip.setStatus(TripStatus.ONGOING);
            }
            case CANCEL -> {
                if (!isAllowedTransition(trip.getStatus(), TripStatus.CANCELLED)) {
                    throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                            "This trip cannot be cancelled in its current state");
                }
                trip.setStatus(TripStatus.CANCELLED);
            }
            case PAUSE, REROUTE, REQUEST_DRIVER_UPDATE -> {
                if (trip.getStatus() == TripStatus.COMPLETED || trip.getStatus() == TripStatus.CANCELLED) {
                    throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
                            "A closed trip cannot receive operational actions");
                }
            }
        }
        Trip saved = tripRepository.save(trip);
        if (previous != saved.getStatus()) {
            recordStatus(saved, previous, saved.getStatus(), actor, note);
        }
        TripOperationalAction actionEntity = new TripOperationalAction();
        actionEntity.setTrip(saved);
        actionEntity.setActor(userRepository.getReferenceById(actor.userId()));
        actionEntity.setActionType(action);
        actionEntity.setNote(note);
        return TripOperationalActionResponse.from(tripOperationalActionRepository.save(actionEntity));
    }

    @Transactional(readOnly = true)
    public Page<TripOperationalActionResponse> operationalActions(
            AuthenticatedUser actor, UUID tripId, Pageable pageable) {
        if (actor == null || actor.role() == null) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        if (actor.role() == UserRole.CUSTOMER
                || (actor.role() != UserRole.SUPER_ADMIN
                && !tripAccessService.canAccess(actor, tripId))) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return tripOperationalActionRepository.findByTrip_IdOrderByCreatedAtDesc(tripId, pageable)
                .map(TripOperationalActionResponse::from);
    }

    @Transactional(readOnly = true)
    public List<TripResponse> getActiveTripsForRider(UUID riderId) {
        return tripRepository.findByRiderIdAndStatusIn(riderId,
                        List.of(TripStatus.SCHEDULED, TripStatus.ONGOING, TripStatus.DELAYED))
                .stream().map(t -> TripResponse.from(t, aggregateItems(t))).toList();
    }

    @Transactional(readOnly = true)
    public List<TripResponse> getTripHistoryForRider(UUID riderId) {
        return tripRepository.findByRiderIdAndStatusIn(riderId,
                        List.of(TripStatus.COMPLETED, TripStatus.CANCELLED))
                .stream().map(t -> TripResponse.from(t, aggregateItems(t))).toList();
    }

    private Trip getOrganizationTripForUpdate(AuthenticatedUser actor, UUID tripId) {
        if (actor == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        if (actor.role() == UserRole.SUPER_ADMIN) {
            return tripRepository.findByIdForUpdate(tripId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
        }
        if (actor.organizationId() == null) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        return tripRepository.findByIdAndOrganizationForUpdate(tripId, actor.organizationId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
    }

    private Trip getAssignedTrip(AuthenticatedUser actor, UUID tripId) {
        if (actor == null || actor.role() != UserRole.DRIVER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only the assigned driver may perform this action");
        }
        return tripRepository.findByIdAndRiderForUpdate(tripId, actor.userId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND,
                        "Trip is not assigned to this driver"));
    }

    private UUID requireOrganization(AuthenticatedUser actor) {
        if (actor == null || actor.organizationId() == null
                || actor.role() == UserRole.CUSTOMER || actor.role() == UserRole.DRIVER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "An organization identity is required");
        }
        return actor.organizationId();
    }

    private List<PurchaseOrderShipmentGroup> buildManufacturerStops(AuthenticatedUser actor, UUID organizationId,
                                                                    Trip trip, TripRequest request) {
        LinkedHashMap<UUID, List<PurchaseOrderShipment>> byDestination = new LinkedHashMap<>();
        LinkedHashMap<UUID, TripRequest.TripStopRequest> firstStop = new LinkedHashMap<>();
        Warehouse originWarehouse = null;
        Set<UUID> seen = new LinkedHashSet<>();
        for (TripRequest.TripStopRequest stopReq : request.stops()) {
            if (stopReq.stockItemId() != null) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Delivery stops must reference purchase orders");
            }
            List<UUID> purchaseOrderIds = purchaseOrderIds(stopReq);
            if (purchaseOrderIds.isEmpty()) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "Delivery stops must reference purchase orders");
            }
            for (UUID purchaseOrderId : purchaseOrderIds) {
                if (!seen.add(purchaseOrderId)) {
                    throw new ApiException(ErrorCode.BAD_REQUEST, "A purchase order can only appear once on a trip");
                }
                PurchaseOrderShipment shipment = purchaseOrderShipmentRepository
                        .findByPurchaseOrderIdForUpdate(purchaseOrderId)
                        .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                                "Pack this purchase order before adding it to a trip"));
                PurchaseOrder order = shipment.getPurchaseOrder();
                requireManufacturerPurchaseOrder(organizationId, order, shipment);
                Warehouse destination = order.getDestinationWarehouse();
                if (destination == null || destination.getId() == null) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            "Purchase order " + order.getPurchaseOrderNumber() + " has no destination warehouse");
                }
                Warehouse origin = shipment.getOriginWarehouse();
                if (origin == null || origin.getId() == null) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            "Purchase order " + order.getPurchaseOrderNumber() + " has no origin warehouse");
                }
                if (originWarehouse == null) {
                    originWarehouse = origin;
                } else if (!originWarehouse.getId().equals(origin.getId())) {
                    throw new ApiException(ErrorCode.BAD_REQUEST,
                            "Purchase orders on one trip must leave from the same warehouse");
                }
                byDestination.computeIfAbsent(destination.getId(), ignored -> new ArrayList<>()).add(shipment);
                firstStop.putIfAbsent(destination.getId(), stopReq);
            }
        }
        copyWarehousePin(trip, originWarehouse);
        List<PurchaseOrderShipmentGroup> groups = new ArrayList<>();
        int sequence = 1;
        for (Map.Entry<UUID, List<PurchaseOrderShipment>> entry : byDestination.entrySet()) {
            TripRequest.TripStopRequest stopReq = firstStop.get(entry.getKey());
            Warehouse destination = entry.getValue().get(0).getPurchaseOrder().getDestinationWarehouse();
            TripStop stop = new TripStop();
            stop.setSequence(sequence);
            stop.setStatus(sequence == 1 ? StopStatus.IN_PROGRESS : StopStatus.PENDING);
            boolean warehousePin = hasPin(destination.getLatitude(), destination.getLongitude());
            stop.setLocationName(destination.getName() != null ? destination.getName() : stopReq.location().name());
            stop.setLocationAddress(destination.getAddress() != null
                    ? destination.getAddress() : stopReq.location().address());
            stop.setLocationLat(warehousePin ? destination.getLatitude() : stopReq.location().latitude());
            stop.setLocationLng(warehousePin ? destination.getLongitude() : stopReq.location().longitude());
            stop.setEtaLabel(stopReq.etaLabel());
            stop.setDistanceFromPreviousKm(stopReq.distanceFromPreviousKm());
            stop.setContactName(stopReq.contactName());
            stop.setContactPhone(stopReq.contactPhone());
            PurchaseOrderShipmentGroup group = openCombinedGroup(actor, entry.getValue());
            stop.setPurchaseOrderShipmentGroup(group);
            trip.addStop(stop);
            groups.add(group);
            sequence++;
        }
        return groups;
    }

    private List<UUID> purchaseOrderIds(TripRequest.TripStopRequest stop) {
        LinkedHashSet<UUID> ids = new LinkedHashSet<>();
        if (stop.purchaseOrderIds() != null) {
            ids.addAll(stop.purchaseOrderIds());
        }
        if (stop.orderId() != null) {
            ids.add(stop.orderId());
        }
        return List.copyOf(ids);
    }

    private void requireManufacturerPurchaseOrder(UUID organizationId, PurchaseOrder order,
                                                   PurchaseOrderShipment shipment) {
        if (order.getSupplierOrganization() == null
                || !organizationId.equals(order.getSupplierOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Purchase order belongs to another manufacturer");
        }
        if (order.getStatus() != PurchaseOrderStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Purchase order " + order.getPurchaseOrderNumber() + " must be accepted before it can go on a trip");
        }
        if (!purchaseOrderPaid(order)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Purchase order " + order.getPurchaseOrderNumber() + " must be paid before it can go on a trip");
        }
        if (shipment.getStatus() != PurchaseOrderShipmentStatus.READY_FOR_DISPATCH || !purchaseOrderPacked(order)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Purchase order " + order.getPurchaseOrderNumber() + " must be ready for dispatch");
        }
        purchaseOrderShipmentGroupRepository.findIdByShipmentId(shipment.getId()).ifPresent(groupId -> {
            PurchaseOrderShipmentGroup existing = purchaseOrderShipmentGroupRepository.findByIdForUpdate(groupId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
            if (existing.getTrip() != null || existing.getStatus() != ManufacturerShipmentStatus.CREATED) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "Purchase order " + order.getPurchaseOrderNumber() + " is already on a trip");
            }
        });
    }

    private boolean purchaseOrderPaid(PurchaseOrder order) {
        if (order.getCheckout() != null && order.getCheckout().getPayment() != null) {
            return order.getCheckout().getPayment().getStatus() == CheckoutPaymentStatus.SUCCESS;
        }
        return FulfilmentGate.paidInFull(order,
                purchaseOrderSettlementRepository.findByPurchaseOrderIdOrderByCreatedAtDesc(order.getId()));
    }

    private boolean purchaseOrderPacked(PurchaseOrder order) {
        if (order.getPackageCount() < 1 || order.getItems() == null || order.getItems().isEmpty()) {
            return false;
        }
        return order.getItems().stream().allMatch(item -> item.getQuantity() > 0
                && item.getQuantity() == item.getPickedQuantity()
                && item.getQuantity() == item.getPackedQuantity());
    }

    private PurchaseOrderShipmentGroup openCombinedGroup(AuthenticatedUser actor,
                                                         List<PurchaseOrderShipment> shipments) {
        for (PurchaseOrderShipment shipment : shipments) {
            purchaseOrderShipmentGroupRepository.findIdByShipmentId(shipment.getId()).ifPresent(groupId -> {
                PurchaseOrderShipmentGroup existing = purchaseOrderShipmentGroupRepository.findByIdForUpdate(groupId)
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
                existing.getShipments().removeIf(candidate -> candidate.getId().equals(shipment.getId()));
                purchaseOrderShipmentGroupRepository.saveAndFlush(existing);
            });
        }
        PurchaseOrder order = shipments.get(0).getPurchaseOrder();
        PurchaseOrderShipmentGroup group = new PurchaseOrderShipmentGroup();
        group.setManufacturerOrganization(order.getSupplierOrganization());
        group.setShipmentReference("MFS-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        group.setStatus(ManufacturerShipmentStatus.CREATED);
        group.setOriginWarehouse(shipments.get(0).getOriginWarehouse());
        group.setDestinationWarehouse(order.getDestinationWarehouse());
        group.setCreatedBy(userRepository.findById(actor.userId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "User not found")));
        group.getShipments().addAll(shipments);
        return purchaseOrderShipmentGroupRepository.save(group);
    }

    private void copyWarehousePin(Trip trip, Warehouse warehouse) {
        if (warehouse != null && hasPin(warehouse.getLatitude(), warehouse.getLongitude())) {
            trip.setOriginName(warehouse.getName());
            trip.setOriginAddress(warehouse.getAddress());
            trip.setOriginLat(warehouse.getLatitude());
            trip.setOriginLng(warehouse.getLongitude());
        }
    }

    private void requireMappedRoute(Trip trip) {
        requireTripPin(trip.getOriginLat(), trip.getOriginLng(), "The trip origin");
        for (TripStop stop : trip.getStops()) {
            String label = stop.getLocationName() == null ? "A trip stop" : stop.getLocationName();
            requireTripPin(stop.getLocationLat(), stop.getLocationLng(), label);
        }
    }

    private boolean hasPin(Double latitude, Double longitude) {
        return latitude != null && longitude != null
                && !(latitude == 0d && longitude == 0d);
    }

    private static void requireTripPin(Double latitude, Double longitude, String label) {
        if (latitude == null || longitude == null || (latitude == 0d && longitude == 0d)) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    label + " needs a map pin before this shipment can go on a trip.");
        }
    }

    /**
     * Completes the manufacturer stop when the distributor records receipt
     * before the driver enters the delivery code.
     */
    @Transactional
    public void completeManufacturerHandover(UUID groupId) {
        PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository.findForDeliveryCode(groupId)
                .orElse(null);
        if (group == null || group.getTrip() == null) return;
        Trip trip = tripRepository.findById(group.getTrip().getId()).orElse(null);
        if (trip == null || (trip.getStatus() != TripStatus.ONGOING && trip.getStatus() != TripStatus.DELAYED)) {
            return;
        }
        TripStop stop = trip.getStops().stream()
                .filter(candidate -> candidate.getPurchaseOrderShipmentGroup() != null
                        && groupId.equals(candidate.getPurchaseOrderShipmentGroup().getId()))
                .findFirst()
                .orElse(null);
        if (stop == null || stop.getStatus() == StopStatus.COMPLETED) return;
        completeConfirmedStop(trip, stop);
    }

    private Trip completeConfirmedStop(Trip trip, TripStop stop) {
        stop.setStatus(StopStatus.COMPLETED);
        trip.getStops().stream()
                .filter(candidate -> candidate.getStatus() == StopStatus.PENDING
                        && candidate.getSequence() == stop.getSequence() + 1)
                .findFirst()
                .ifPresent(next -> next.setStatus(StopStatus.IN_PROGRESS));
        if (trip.getStops().stream().allMatch(candidate -> candidate.getStatus() == StopStatus.COMPLETED)) {
            trip.setStatus(TripStatus.COMPLETED);
            releaseFleet(trip);
        } else {
            trip.setStatus(TripStatus.ONGOING);
        }
        return tripRepository.save(trip);
    }

    private void occupyFleet(Trip trip) {
        if (trip.getRider() != null) {
            riderProfileRepository.findById(trip.getRider().getId()).ifPresent(profile -> {
                profile.setAvailable(false);
                riderProfileRepository.save(profile);
            });
        }
        if (trip.getVehicle() != null) {
            if (trip.getVehicle().getStatus() == VehicleStatus.MAINTENANCE) {
                throw new ApiException(ErrorCode.CONFLICT, "A vehicle in maintenance cannot be dispatched");
            }
            trip.getVehicle().setStatus(VehicleStatus.ACTIVE);
            vehicleRepository.save(trip.getVehicle());
        }
    }

    private void releaseFleet(Trip trip) {
        if (trip.getRider() == null) return;
        boolean stillAssigned = tripRepository.existsByRider_IdAndStatusInAndIdNot(
                trip.getRider().getId(),
                List.of(TripStatus.SCHEDULED, TripStatus.ONGOING, TripStatus.DELAYED),
                trip.getId());
        if (stillAssigned) return;
        riderProfileRepository.findById(trip.getRider().getId()).ifPresent(profile -> {
            profile.setAvailable(true);
            riderProfileRepository.save(profile);
        });
    }

    private PurchaseOrderShipmentGroup attachPurchaseOrder(AuthenticatedUser actor, UUID organizationId,
                                                           TripStop stop, UUID purchaseOrderId) {
        PurchaseOrderShipment shipment = purchaseOrderShipmentRepository
                .findByPurchaseOrderIdForUpdate(purchaseOrderId)
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                        "Pack this purchase order before adding it to a trip"));
        if (shipment.getPurchaseOrder() == null
                || shipment.getPurchaseOrder().getSupplierOrganization() == null
                || !organizationId.equals(shipment.getPurchaseOrder().getSupplierOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Purchase order belongs to another organization");
        }
        if (shipment.getStatus() != PurchaseOrderShipmentStatus.READY_FOR_DISPATCH) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Pack this purchase order before adding it to a trip");
        }
        if (shipment.getOriginWarehouse() == null || shipment.getDestinationWarehouse() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "This purchase order has no origin and destination warehouse");
        }
        PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository
                .findIdByShipmentId(shipment.getId())
                .flatMap(purchaseOrderShipmentGroupRepository::findByIdForUpdate)
                .orElse(null);
        if (group == null) {
            group = new PurchaseOrderShipmentGroup();
            group.setShipmentReference("MFS-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
            group.setManufacturerOrganization(shipment.getPurchaseOrder().getSupplierOrganization());
            group.setOriginWarehouse(shipment.getOriginWarehouse());
            group.setDestinationWarehouse(shipment.getDestinationWarehouse());
            group.setStatus(ManufacturerShipmentStatus.CREATED);
            group.setCreatedBy(userRepository.getReferenceById(actor.userId()));
            group.setShipments(new ArrayList<>(List.of(shipment)));
            group = purchaseOrderShipmentGroupRepository.save(group);
        } else if (group.getTrip() != null || group.getStatus() != ManufacturerShipmentStatus.CREATED) {
            throw new ApiException(ErrorCode.CONFLICT, "This purchase order is already on a trip");
        }
        stop.setPurchaseOrderShipmentGroup(group);
        Warehouse destination = group.getDestinationWarehouse();
        if (destination != null && destination.getName() != null && !destination.getName().isBlank()) {
            stop.setLocationName(destination.getName());
        }
        if (destination != null && destination.getAddress() != null && !destination.getAddress().isBlank()) {
            stop.setLocationAddress(destination.getAddress());
        }
        if (destination != null && destination.getLatitude() != null && destination.getLongitude() != null) {
            stop.setLocationLat(destination.getLatitude());
            stop.setLocationLng(destination.getLongitude());
        }
        return group;
    }

    private void issueManufacturerDeliveryCode(TripStop stop, PurchaseOrderShipmentGroup group) {
        PurchaseOrder purchaseOrder = group.getShipments() == null ? null : group.getShipments().stream()
                .map(PurchaseOrderShipment::getPurchaseOrder)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
        if (purchaseOrder == null || purchaseOrder.getBuyerOrganization() == null) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This shipment has no distributor to receive the delivery code");
        }
        UUID buyerId = purchaseOrder.getBuyerOrganization().getId();
        List<User> recipients = distributorSignInRecipients(group, buyerId);
        if (recipients.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "The distributor has no sign-in email to receive the delivery code");
        }
        String reference = group.getShipments().stream()
                .map(PurchaseOrderShipment::getPurchaseOrder)
                .filter(java.util.Objects::nonNull)
                .map(PurchaseOrder::getPurchaseOrderNumber)
                .filter(value -> value != null && !value.isBlank())
                .distinct()
                .collect(java.util.stream.Collectors.joining(", "));
        String orderReference = reference.isBlank() ? null : reference;
        String instruction = "Enter this code in the distributor workspace, with the account you use to sign in, to complete the trip.";
        DeliveryOtpResponse issued = otpService.issueDelivery(recipients.get(0), stop, orderReference, instruction);
        for (int index = 1; index < recipients.size(); index++) {
            otpService.sendDeliveryCopy(recipients.get(index), issued.code(), issued.expiresInMinutes(),
                    orderReference, instruction);
        }
    }

    /**
     * The account that placed the order, then any other active distributor admin
     * in that organization. Both use the website sign-in email.
     */
    private List<User> distributorSignInRecipients(PurchaseOrderShipmentGroup group, UUID buyerId) {
        Map<String, User> byEmail = new LinkedHashMap<>();
        if (group.getShipments() != null) {
            for (PurchaseOrderShipment shipment : group.getShipments()) {
                PurchaseOrder order = shipment.getPurchaseOrder();
                if (order != null) {
                    addSignInRecipient(byEmail, order.getCreatedBy(), buyerId);
                }
            }
        }
        userRepository.findByOrganization_IdAndRole(buyerId, UserRole.DISTRIBUTOR_ADMIN, Pageable.unpaged())
                .forEach(user -> addSignInRecipient(byEmail, user, buyerId));
        return new ArrayList<>(byEmail.values());
    }

    private static void addSignInRecipient(Map<String, User> byEmail, User user, UUID buyerId) {
        if (user == null || user.getStatus() != UserStatus.ACTIVE) return;
        if (user.getEmail() == null || user.getEmail().isBlank()) return;
        if (user.getOrganization() == null || !buyerId.equals(user.getOrganization().getId())) return;
        byEmail.putIfAbsent(user.getEmail().trim().toLowerCase(Locale.ROOT), user);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public PurchaseOrderShipmentResponse confirmDistributorDeliveryCode(AuthenticatedUser actor, UUID shipmentId,
                                                                        String otp) {
        if (actor == null || actor.organizationId() == null
                || (actor.role() != UserRole.DISTRIBUTOR_ADMIN && actor.role() != UserRole.DISTRIBUTOR_STAFF)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only the receiving distributor can enter the delivery code");
        }
        PurchaseOrderShipment shipment = purchaseOrderShipmentRepository.findByIdWithDetailsForUpdate(shipmentId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment not found"));
        PurchaseOrder purchaseOrder = shipment.getPurchaseOrder();
        if (purchaseOrder == null || purchaseOrder.getBuyerOrganization() == null
                || !actor.organizationId().equals(purchaseOrder.getBuyerOrganization().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "This shipment belongs to another distributor");
        }
        if (purchaseOrder.getStatus() == PurchaseOrderStatus.FULFILLED) {
            throw new ApiException(ErrorCode.CONFLICT, "This purchase order is already fulfilled");
        }
        UUID groupId = purchaseOrderShipmentGroupRepository.findIdByShipmentId(shipmentId)
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                        "Dispatch this shipment on a trip before entering the delivery code"));
        PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository.findForDeliveryCode(groupId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
        if (group.getTrip() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "Dispatch this shipment on a trip before entering the delivery code");
        }
        Trip trip = tripRepository.findById(group.getTrip().getId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Trip not found"));
        TripStop stop = trip.getStops().stream()
                .filter(candidate -> candidate.getPurchaseOrderShipmentGroup() != null
                        && groupId.equals(candidate.getPurchaseOrderShipmentGroup().getId()))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT, "This shipment is not a stop on the trip"));
        if (stop.getStatus() != StopStatus.IN_PROGRESS) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Only the active stop can be completed with the delivery code");
        }
        confirmManufacturerDelivery(actor, stop, otp);
        completeConfirmedStop(trip, stop);
        return PurchaseOrderShipmentResponse.from(shipment);
    }

    /**
     * Emails a new delivery code for a stop that is already on the road.
     * Used when the previous code was lost. The old pending code is retired.
     */
    @Transactional
    public void reissueDeliveryCode(UUID stopId) {
        TripStopRepository tripStopRepository = optionalTripStopRepository();
        if (tripStopRepository == null) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "Delivery codes cannot be reissued");
        }
        TripStop stop = tripStopRepository.findById(stopId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Stop not found"));
        if (stop.getStatus() != StopStatus.IN_PROGRESS || stop.getPurchaseOrderShipmentGroup() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "This stop is not waiting for a delivery code");
        }
        PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository
                .findForDeliveryCode(stop.getPurchaseOrderShipmentGroup().getId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
        if (group.getStatus() != ManufacturerShipmentStatus.IN_TRANSIT) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Dispatch the trip before sending the delivery code");
        }
        issueManufacturerDeliveryCode(stop, group);
    }

    private void confirmManufacturerDelivery(AuthenticatedUser actor, TripStop stop, String otp) {
        PurchaseOrderShipmentGroup group = purchaseOrderShipmentGroupRepository
                .findForDeliveryCode(stop.getPurchaseOrderShipmentGroup().getId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Shipment group not found"));
        if (group.getStatus() != ManufacturerShipmentStatus.IN_TRANSIT) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Dispatch the trip before confirming this delivery");
        }
        otpService.verifyDelivery(stop, otp);
        java.time.OffsetDateTime now = java.time.OffsetDateTime.now();
        for (PurchaseOrderShipment shipment : group.getShipments()) {
            if (shipment.getStatus() == PurchaseOrderShipmentStatus.CANCELLED) {
                continue;
            }
            if (shipment.getStatus() == PurchaseOrderShipmentStatus.IN_TRANSIT) {
                shipment.setStatus(PurchaseOrderShipmentStatus.DELIVERED);
                shipment.setDeliveredAt(now);
            } else if (shipment.getStatus() != PurchaseOrderShipmentStatus.RECEIVED
                    && shipment.getStatus() != PurchaseOrderShipmentStatus.DELIVERED) {
                throw new ApiException(ErrorCode.CONFLICT, "Dispatch this shipment before it can be fulfilled");
            }
            PurchaseOrder purchaseOrder = shipment.getPurchaseOrder();
            if (purchaseOrder != null && purchaseOrder.getStatus() != PurchaseOrderStatus.FULFILLED) {
                purchaseOrder.setStatus(PurchaseOrderStatus.FULFILLED);
                purchaseOrder.setFulfilledAt(now);
            }
            purchaseOrderShipmentRepository.save(shipment);
        }
        group.setStatus(ManufacturerShipmentStatus.DELIVERED);
        purchaseOrderShipmentGroupRepository.save(group);
        NotificationService notificationService = optionalNotificationService();
        if (notificationService != null && group.getManufacturerOrganization() != null) {
            String number = group.getShipments().stream()
                    .map(PurchaseOrderShipment::getPurchaseOrder)
                    .filter(java.util.Objects::nonNull)
                    .map(PurchaseOrder::getPurchaseOrderNumber)
                    .filter(value -> value != null && !value.isBlank())
                    .findFirst()
                    .orElse(group.getShipmentReference());
            for (User admin : userRepository.findByOrganization_IdAndRole(
                    group.getManufacturerOrganization().getId(), UserRole.MANUFACTURER_ADMIN,
                    PageRequest.of(0, 20))) {
                if (admin.getStatus() != UserStatus.ACTIVE) {
                    continue;
                }
                notificationService.create(admin, "Purchase order fulfilled",
                        number + " was confirmed with the delivery code and is fulfilled.",
                        NotificationType.DELIVERY, NotificationPriority.HIGH,
                        group.getId(), "PURCHASE_ORDER_FULFILLED");
            }
        }
    }

    private void resolvePinsAndRoute(Trip trip) {
        if (routePlanningService == null) {
            return;
        }
        if (missingPin(trip.getOriginLat(), trip.getOriginLng())) {
            RoutePlanningService.GeoPoint origin = routePlanningService.geocode(trip.getOriginAddress());
            trip.setOriginLat(origin.latitude());
            trip.setOriginLng(origin.longitude());
        }
        for (TripStop stop : trip.getStops()) {
            if (missingPin(stop.getLocationLat(), stop.getLocationLng())) {
                RoutePlanningService.GeoPoint point = routePlanningService.geocode(stop.getLocationAddress());
                stop.setLocationLat(point.latitude());
                stop.setLocationLng(point.longitude());
            }
        }
        java.util.List<RoutePlanningService.GeoPoint> points = new java.util.ArrayList<>();
        points.add(new RoutePlanningService.GeoPoint(trip.getOriginLat(), trip.getOriginLng()));
        for (TripStop stop : trip.getStops()) {
            points.add(new RoutePlanningService.GeoPoint(stop.getLocationLat(), stop.getLocationLng()));
        }
        RoutePlanningService.PlannedRoute route = routePlanningService.route(points);
        if (route == null) {
            return;
        }
        trip.setRouteGeometry(route.geometry());
        trip.setTotalDistanceKm(route.distanceKm());
        trip.setEstimatedDurationSeconds(route.durationSeconds());
    }

    private NotificationService optionalNotificationService() {
        return notificationServiceProvider == null ? null : notificationServiceProvider.getIfAvailable();
    }

    private TripStopRepository optionalTripStopRepository() {
        return tripStopRepositoryProvider == null ? null : tripStopRepositoryProvider.getIfAvailable();
    }

    private static boolean missingPin(Double latitude, Double longitude) {
        return latitude == null || longitude == null || (latitude == 0.0 && longitude == 0.0);
    }

    private static boolean isAllowedTransition(TripStatus current, TripStatus requested) {
        if (requested == null || current == requested) return false;
        return switch (current) {
            case SCHEDULED -> requested == TripStatus.ONGOING
                    || requested == TripStatus.DELAYED || requested == TripStatus.CANCELLED;
            case ONGOING -> requested == TripStatus.DELAYED
                    || requested == TripStatus.COMPLETED || requested == TripStatus.CANCELLED;
            case DELAYED -> requested == TripStatus.ONGOING || requested == TripStatus.CANCELLED;
            case COMPLETED, CANCELLED -> false;
        };
    }

    private void validateStopSequences(TripRequest request) {
        List<Integer> sortedSequences = request.stops().stream()
                .map(TripRequest.TripStopRequest::sequence)
                .sorted()
                .toList();
        for (int index = 0; index < sortedSequences.size(); index++) {
            int expected = index + 1;
            if (sortedSequences.get(index) != expected) {
                throw new ApiException(ErrorCode.BAD_REQUEST,
                        "Trip stop sequence numbers must be consecutive starting at 1");
            }
        }
    }

    private void recordStatus(Trip trip, TripStatus from, TripStatus to,
                              AuthenticatedUser actor, String note) {
        TripStatusHistory history = new TripStatusHistory();
        history.setTrip(trip);
        history.setFromStatus(from);
        history.setToStatus(to);
        history.setChangedBy(userRepository.getReferenceById(actor.userId()));
        history.setNote(note);
        tripStatusHistoryRepository.save(history);
    }

    private List<TripItemResponse> aggregateItems(Trip trip) {
        Map<String, TripItemResponse> itemMap = new LinkedHashMap<>();
        boolean directOrderIncluded = false;
        if (trip.getOrder() != null) {
            addOrderItems(itemMap, trip.getOrder());
            directOrderIncluded = true;
        }
        for (TripStop stop : trip.getStops()) {
            if (stop.getOrder() != null) {
                if (!directOrderIncluded || !stop.getOrder().getId().equals(trip.getOrder().getId())) {
                    addOrderItems(itemMap, stop.getOrder());
                }
            } else if (stop.getStockItem() != null) {
                addStockItem(itemMap, stop.getStockItem(), stop.getRestockQuantity());
            }
        }
        return new ArrayList<>(itemMap.values());
    }

    private TripResponse customerResponse(Trip trip, UUID customerId) {
        Map<String, TripItemResponse> itemMap = new LinkedHashMap<>();
        if (trip.getOrder() != null && trip.getOrder().getCustomer() != null
                && customerId.equals(trip.getOrder().getCustomer().getId())) {
            addOrderItems(itemMap, trip.getOrder());
        }
        for (TripStop stop : trip.getStops()) {
            if (stop.getOrder() != null && stop.getOrder().getCustomer() != null
                    && customerId.equals(stop.getOrder().getCustomer().getId())
                    && (trip.getOrder() == null || !stop.getOrder().getId().equals(trip.getOrder().getId()))) {
                addOrderItems(itemMap, stop.getOrder());
            }
        }
        return TripResponse.fromCustomer(trip, new ArrayList<>(itemMap.values()), customerId);
    }

    private static void addOrderItems(Map<String, TripItemResponse> itemMap, Order order) {
        for (OrderItem item : order.getOrderItems()) {
            StockItem stock = item.getStockItem();
            String key = stock.getId().toString();
            TripItemResponse current = itemMap.getOrDefault(key,
                    new TripItemResponse(key, stock.getName(), stock.getSku(), "unit", 0));
            itemMap.put(key, new TripItemResponse(current.id(), current.productName(), current.brand(),
                    current.unitLabel(), current.quantity() + item.getQuantity()));
        }
    }

    private static void addStockItem(Map<String, TripItemResponse> itemMap, StockItem stock, Integer quantity) {
        String key = stock.getId().toString();
        TripItemResponse current = itemMap.getOrDefault(key,
                new TripItemResponse(key, stock.getName(), stock.getSku(), "unit", 0));
        itemMap.put(key, new TripItemResponse(current.id(), current.productName(), current.brand(),
                current.unitLabel(), current.quantity() + (quantity == null ? 0 : quantity)));
    }

    private static boolean allStopsCompleted(Trip trip) {
        return !trip.getStops().isEmpty()
                && trip.getStops().stream().allMatch(stop -> stop.getStatus() == StopStatus.COMPLETED);
    }

    private void auditDelivery(AuthenticatedUser actor, Trip trip, String action, String description,
                               boolean succeeded) {
        if (activityAuditService != null && trip != null && trip.getId() != null) {
            activityAuditService.record(actor == null ? null : actor.userId(), action, "DELIVERY",
                    trip.getId(), description, succeeded);
        }
    }
}
