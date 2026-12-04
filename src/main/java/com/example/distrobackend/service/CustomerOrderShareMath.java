package com.example.distrobackend.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Goods fee is half-up to currency scale. The goods share is the remainder,
 * so fee plus goods share plus delivery equals the amount paid.
 */
public final class CustomerOrderShareMath {
    private CustomerOrderShareMath() {}

    public record Split(BigDecimal fee, BigDecimal goodsShare, BigDecimal delivery, BigDecimal paid) {}

    public static Split split(BigDecimal goods, BigDecimal delivery, BigDecimal ratePercent, int scale) {
        BigDecimal normalizedGoods = goods.setScale(scale, RoundingMode.UNNECESSARY);
        BigDecimal fee = normalizedGoods.multiply(ratePercent)
                .divide(new BigDecimal("100"), scale, RoundingMode.HALF_UP);
        return splitWithFee(normalizedGoods, delivery, fee, scale);
    }

    public static Split splitWithFee(BigDecimal goods, BigDecimal delivery, BigDecimal fee, int scale) {
        BigDecimal normalizedGoods = goods.setScale(scale, RoundingMode.UNNECESSARY);
        BigDecimal normalizedDelivery = delivery.setScale(scale, RoundingMode.UNNECESSARY);
        BigDecimal normalizedFee = fee.setScale(scale, RoundingMode.UNNECESSARY);
        if (normalizedFee.signum() < 0 || normalizedFee.compareTo(normalizedGoods) > 0) {
            throw new IllegalArgumentException("fee must be between zero and the goods amount");
        }
        BigDecimal goodsShare = normalizedGoods.subtract(normalizedFee);
        BigDecimal paid = normalizedGoods.add(normalizedDelivery);
        if (normalizedFee.add(goodsShare).add(normalizedDelivery).compareTo(paid) != 0) {
            throw new IllegalStateException("Customer order shares do not add up to the amount paid");
        }
        return new Split(normalizedFee, goodsShare, normalizedDelivery, paid);
    }
}
