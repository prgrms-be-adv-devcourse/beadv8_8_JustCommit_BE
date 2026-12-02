package com.justcommit.backend.notification.infrastructure.messaging.event;

import java.time.LocalDateTime;

// 구매자 반품 신청 (market.events.v1, #382). 주문상품당 1건. 사유 코드는 알림에 쓰지 않아 받지 않는다
public record ReturnRequestedEvent(Long returnRequestId, Long orderItemId, Long orderId, Long sellerOrderId,
                                   Long buyerId, Long sellerId, String productName, LocalDateTime requestedAt) {
}
