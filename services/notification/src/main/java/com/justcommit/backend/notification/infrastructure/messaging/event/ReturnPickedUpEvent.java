package com.justcommit.backend.notification.infrastructure.messaging.event;

import java.time.LocalDateTime;

// 반품 배송 수거 (market.events.v1, #773). 반품 배송당 1건, itemSummary는 반품한 상품명
public record ReturnPickedUpEvent(Long shipmentId, Long orderId, Long sellerOrderId, Long sellerId,
                                  String itemSummary, LocalDateTime pickedUpAt) {
}
