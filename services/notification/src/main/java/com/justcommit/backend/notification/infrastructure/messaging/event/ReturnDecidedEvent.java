package com.justcommit.backend.notification.infrastructure.messaging.event;

import java.time.LocalDateTime;

// 반품 승인 · 거절 (market.events.v1, #383). ReturnApproved · ReturnRejected는 칸이 같아 record 하나로 받는다
public record ReturnDecidedEvent(Long returnRequestId, Long orderItemId, Long orderId, Long sellerOrderId,
                                 Long buyerId, Long sellerId, String productName, ReturnDecidedBy decidedBy,
                                 LocalDateTime decidedAt) {
}
