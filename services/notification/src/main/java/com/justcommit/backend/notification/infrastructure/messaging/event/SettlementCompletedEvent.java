package com.justcommit.backend.notification.infrastructure.messaging.event;

import java.math.BigDecimal;
import java.time.LocalDateTime;

// 정산 지급 완료 (settlement.events.v1, #438). 정산 하나당 한 번, payoutAmount가 음수면 판매자 잔액에서 회수한 정산
// 알림에 쓰지 않는 금액 칸(saleAmount · fee · sellerBurdenAmount)은 받지 않는다
public record SettlementCompletedEvent(Long settlementId, Long sellerOrderId, Long sellerId, BigDecimal payoutAmount,
                                       String itemSummary, LocalDateTime completedAt) {
}
