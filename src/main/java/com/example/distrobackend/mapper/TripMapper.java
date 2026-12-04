package com.example.distrobackend.mapper;

import com.example.distrobackend.Domain.entity.Trip;
import com.example.distrobackend.Domain.entity.TripStop;
import com.example.distrobackend.Domain.enums.TripStatus;
import com.example.distrobackend.dto.TripItemResponse;
import com.example.distrobackend.dto.TripLocation;
import com.example.distrobackend.dto.TripResponse;
import com.example.distrobackend.dto.TripStopResponse;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

public class TripMapper {

    private TripMapper() { }

    public static TripResponse toResponse(Trip trip, List<TripItemResponse> items) {
        return toResponse(trip, items, stop -> true);
    }

    public static TripResponse toCustomerResponse(Trip trip, List<TripItemResponse> items, UUID customerId) {
        return toResponse(trip, items, stop -> stop.getOrder() != null && stop.getOrder().getCustomer() != null
                && customerId.equals(stop.getOrder().getCustomer().getId()));
    }

    private static TripResponse toResponse(Trip trip, List<TripItemResponse> items,
                                           Predicate<TripStop> stopVisibility) {
        TripLocation origin = new TripLocation(trip.getOriginName(), trip.getOriginAddress(),
                trip.getOriginLat(), trip.getOriginLng());
        List<TripStopResponse> stops = trip.getStops().stream().filter(stopVisibility)
                .sorted(Comparator.comparing(TripStop::getSequence, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(stop -> new TripStopResponse(stop.getId().toString(), stop.getSequence(),
                        new TripLocation(stop.getLocationName(), stop.getLocationAddress(),
                                stop.getLocationLat(), stop.getLocationLng()), stop.getStatus(), stop.getEtaLabel(),
                        stop.getDistanceFromPreviousKm(), stop.getOrder() == null ? null : stop.getOrder().getOrderNumber(),
                        stop.getContactName(), stop.getContactPhone(),
                        stop.getPurchaseOrderShipmentGroup() == null ? null
                                : stop.getPurchaseOrderShipmentGroup().getId(),
                        stop.getPurchaseOrderShipmentGroup() == null ? null
                                : stop.getPurchaseOrderShipmentGroup().getShipmentReference(),
                        purchaseOrderNumbers(stop), purchaseOrderIds(stop))).toList();
        boolean assigned = trip.getStatus() == TripStatus.SCHEDULED
                || trip.getStatus() == TripStatus.ONGOING
                || trip.getStatus() == TripStatus.DELAYED;
        boolean onTrip = trip.getStatus() == TripStatus.ONGOING || trip.getStatus() == TripStatus.DELAYED;
        String driverOperationalStatus = trip.getRider() == null ? null : onTrip ? "ON_TRIP" : assigned ? "ASSIGNED" : "AVAILABLE";
        String vehicleStatus = trip.getVehicle() == null || trip.getVehicle().getStatus() == null
                ? null : trip.getVehicle().getStatus().name();
        return new TripResponse(trip.getId().toString(), trip.getTripNumber(), trip.getTripType(), trip.getStatus(),
                trip.getRider() == null ? null : trip.getRider().getId(),
                trip.getRider() == null ? null : trip.getRider().getFullName(),
                trip.getVehicle() == null ? null : trip.getVehicle().getId(),
                trip.getVehicle() == null ? null : trip.getVehicle().getRegistrationNumber(),
                origin, stops, items,
                trip.getScheduledStartLabel(), trip.getTotalDistanceKm() == null ? 0 : trip.getTotalDistanceKm(),
                trip.getRouteGeometry(), trip.getEstimatedDurationSeconds(),
                driverOperationalStatus, vehicleStatus,
                trip.getRider() != null && !assigned,
                trip.getVehicle() != null && !assigned && "ACTIVE".equals(vehicleStatus));
    }

    private static List<String> purchaseOrderNumbers(TripStop stop) {
        if (stop.getPurchaseOrderShipmentGroup() == null) return List.of();
        return stop.getPurchaseOrderShipmentGroup().getShipments().stream()
                .map(shipment -> shipment.getPurchaseOrder().getPurchaseOrderNumber()).toList();
    }

    private static List<UUID> purchaseOrderIds(TripStop stop) {
        if (stop.getPurchaseOrderShipmentGroup() == null) return List.of();
        return stop.getPurchaseOrderShipmentGroup().getShipments().stream()
                .map(shipment -> shipment.getPurchaseOrder().getId()).toList();
    }
}
