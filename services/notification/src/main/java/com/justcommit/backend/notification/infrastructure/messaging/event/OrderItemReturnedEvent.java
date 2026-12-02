package com.justcommit.backend.notification.infrastructure.messaging.event;

import java.math.BigDecimal;
import java.time.LocalDateTime;

// 반품 완료 = 반품 환불 확정 (market.events.v1, #384). 주문상품당 1건, refundAmount는 상품 금액 (배송비 제외)
public record OrderItemReturnedEvent(Long returnRequestId, Long orderItemId, Long orderId, Long sellerOrderId,
                                     Long buyerId, Long sellerId, String productName, BigDecimal refundAmount,
                                     LocalDateTime returnedAt) {
}
