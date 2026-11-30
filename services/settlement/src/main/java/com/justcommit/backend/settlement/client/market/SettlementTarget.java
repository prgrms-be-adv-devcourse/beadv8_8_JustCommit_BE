package com.justcommit.backend.settlement.client.market;

import java.math.BigDecimal;
import java.time.LocalDateTime;

// market 정산 대상 판매자 주문 한 건 (GET /internal/v1/sellerOrders/settlementTargets).
// type은 market enum 이름을 문자열로 받는다(PURCHASE_CONFIRMED, RETURNED). market이 값을 늘려도 역직렬화가 깨지지 않고,
// 모르는 값은 대사에서 불일치로 드러난다. 금액은 market이 정산 이벤트에 넣은 값과 같은 계산이다
// confirmedAt: 판매자 주문 종료 시각 (정산의 seller_order_closed_at과 같은 값)
public record SettlementTarget(
        Long sellerOrderId,
        Long sellerId,
        String type,
        BigDecimal saleAmount,
        BigDecimal shippingFee,
        BigDecimal sellerBurdenAmount,
        LocalDateTime confirmedAt
) {
}
