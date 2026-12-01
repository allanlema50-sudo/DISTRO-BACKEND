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
        BigDecimal normalizedDelivery = delivery.setScale(scale, RoundingMode.UNNECESSARY);
        BigDecimal fee = normalizedGoods.multiply(ratePercent)
                .divide(new BigDecimal("100"), scale, RoundingMode.HALF_UP);
        BigDecimal goodsShare = normalizedGoods.subtract(fee);
        BigDecimal paid = normalizedGoods.add(normalizedDelivery);
        if (fee.add(goodsShare).add(normalizedDelivery).compareTo(paid) != 0) {
            throw new IllegalStateException("Customer order shares do not add up to the amount paid");
        }
        return new Split(fee, goodsShare, normalizedDelivery, paid);
    }
}
