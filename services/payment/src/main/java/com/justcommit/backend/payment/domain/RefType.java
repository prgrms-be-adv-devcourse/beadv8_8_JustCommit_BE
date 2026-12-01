package com.justcommit.backend.payment.domain;

public enum RefType {
    CHARGE,
    CHARGE_CANCEL,
    ORDER_REFUND,
    PAYMENT,
    SETTLEMENT,
    CASH_OUT,
    // 확정 실패한 인출의 잔액 복원 (ref_id = 인출 건 ID)
    CASH_OUT_RESTORE,

    SETTLEMENT_FEE,
    SHIPPING_FEE,
    ORDER_ITEM_CANCEL_REFUND,
    SHIPPING_FEE_REFUND,

    // REVENUE 판매자 부담금 입금 (ref_id = settlementId)
    SELLER_BURDEN,
    // 마이너스 정산을 판매자 지갑에서 회수한 출금 (ref_id = settlementId)
    SETTLEMENT_COLLECTION,
    // 입금에서 미수금을 먼저 빼 REVENUE로 옮긴 행. 회원 지갑 OUT, REVENUE IN (ref_id = 원인이 된 입금 거래 행 ID)
    RECEIVABLE_COLLECTION
}
