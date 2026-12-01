package com.example.distrobackend.mapper;

import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.OrderItem;
import com.example.distrobackend.Domain.entity.TripStop;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.entity.Vehicle;
import com.example.distrobackend.dto.OrderItemResponse;
import com.example.distrobackend.dto.OrderResponse;

import java.math.BigDecimal;

public class OrderMapper {

    private OrderMapper() { }

    public static OrderResponse toResponse(Order order) {
        return toResponse(order, null);
    }

    public static OrderResponse toResponse(Order order, TripStop delivery) {
        if (order == null) return null;
        User driver = delivery == null || delivery.getTrip() == null ? null : delivery.getTrip().getRider();
        Vehicle vehicle = delivery == null || delivery.getTrip() == null ? null : delivery.getTrip().getVehicle();
        return new OrderResponse(order.getId(), order.getOrderNumber(),
                order.getCustomer() == null ? null : order.getCustomer().getId(),
                order.getOrganization() == null ? null : order.getOrganization().getId(), order.getStatus(),
                order.getDeliveryAddress(), order.getDeliveryLat(), order.getDeliveryLng(),
                order.getSubtotalAmount(), order.getDeliveryFee(), order.getTotalAmount(),
                order.getPackageCount(), order.getCancellationReason(), order.getPlacedAt(), order.getReservationExpiresAt(),
                order.getConfirmedAt(), order.getDeliveredAt(), order.getDeliveryEmailStatus(),
                order.getDeliveryEmailSentAt(), order.getCancelledAt(),
                order.getOrderItems().stream().map(OrderMapper::toItemResponse).toList(),
                driver == null ? null : driver.getId(),
                driver == null ? null : driver.getFullName(),
                driver == null ? null : driver.getPhoneNumber(),
                driver == null ? null : driver.getEmail(),
                driver != null && driver.isAvatarAvailable() ? "/api/users/" + driver.getId() + "/avatar" : null,
                vehicle == null ? null : vehicle.getRegistrationNumber());
    }

    public static OrderItemResponse toItemResponse(OrderItem item) {
        if (item == null) return null;
        BigDecimal lineTotal = item.getLineTotal() != null ? item.getLineTotal()
                : item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
        return new OrderItemResponse(item.getId(), item.getStockItem() == null ? null : item.getStockItem().getId(),
                item.getQuantity(), item.getPickedQuantity(), item.getPackedQuantity(), item.getUnitPrice(), lineTotal);
    }
}
