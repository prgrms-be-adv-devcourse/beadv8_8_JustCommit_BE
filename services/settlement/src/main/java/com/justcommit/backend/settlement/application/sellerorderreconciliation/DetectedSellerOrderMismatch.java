package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;

// 판매자 주문 대사 판정기가 찾은 불일치 한 건. expected는 market 쪽, actual은 정산 쪽 요약이며 sellerId는 넣지 않는다
public record DetectedSellerOrderMismatch(
        Long sellerOrderId,
        SellerOrderMismatchType type,
        String expected,
        String actual
) {
}
