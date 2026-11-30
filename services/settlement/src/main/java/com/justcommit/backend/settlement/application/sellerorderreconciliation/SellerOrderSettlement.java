package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import java.math.BigDecimal;
import java.time.LocalDateTime;

// 판매자 주문 대사가 market과 비교하는 정산 값. 정산 테이블에는 종류 칸이 없어 판매액으로 정한다:
// 구매 확정 정산은 판매액이 0보다 크고(createSettlement가 검증), 전부 반품 정산은 판매액이 0이다(createReturnedSettlement).
// shippingFee는 옛 토픽으로 만든 정산이면 null, sellerOrderClosedAt은 V9 이전 정산이면 null
public record SellerOrderSettlement(
        Long settlementId,
        Long sellerOrderId,
        BigDecimal saleAmount,
        BigDecimal shippingFee,
        BigDecimal sellerBurdenAmount,
        LocalDateTime sellerOrderClosedAt
) {

    static final String PURCHASE_CONFIRMED = "PURCHASE_CONFIRMED";
    static final String RETURNED = "RETURNED";

    String type() {
        return saleAmount != null && saleAmount.signum() > 0 ? PURCHASE_CONFIRMED : RETURNED;
    }
}
