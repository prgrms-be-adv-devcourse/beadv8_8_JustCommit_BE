package com.justcommit.backend.settlement.domain.reconciliation;

// 판매자 주문 대사 불일치 유형 (docs/flows/confirm-settlement.md 「판매자 주문 대사」).
// 정산 대사(MismatchType)와 테이블도 유형도 따로 둔다
public enum SellerOrderMismatchType {
    // market에 종료 기록(confirmedAt)이 있는데 정산이 없음
    MISSING_SETTLEMENT,
    // 정산은 있는데 종류, 판매액, 배송비, 판매자 부담금 중 하나라도 market과 다름
    SETTLEMENT_MISMATCH,
    // 판매자 주문 종료 시각이 대사 기간 안인 정산인데 market 응답에 그 판매자 주문이 없음
    ORPHAN_SETTLEMENT
}
