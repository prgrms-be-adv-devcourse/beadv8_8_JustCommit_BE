package com.justcommit.backend.market;

import com.justcommit.backend.common.messaging.IntegrationEvent;
import com.justcommit.backend.common.messaging.KafkaTopics;

import java.time.LocalDateTime;
import java.util.Objects;

// 반품 배송 수거 → 판매자에게 반품 수거 알림 (market.events.v1, notification, #773).
// 반품 배송은 주문상품마다 하나라 반품 배송당 1번. 반품 배송은 ShipmentStatusChanged를 보내지 않으므로(#383) 따로 둔다
// itemSummary: 반품 배송의 상품 요약 (반품한 상품명)
public record ReturnPickedUpEvent(Long shipmentId, Long orderId, Long sellerOrderId, Long sellerId,
                                  String itemSummary, LocalDateTime pickedUpAt) implements IntegrationEvent {

    public ReturnPickedUpEvent {
        Objects.requireNonNull(shipmentId, "shipmentId");
        Objects.requireNonNull(sellerOrderId, "sellerOrderId");
    }

    @Override
    public String topic() {
        return KafkaTopics.MARKET_EVENTS;
    }

    @Override
    public String eventType() {
        return "ReturnPickedUp";
    }

    @Override
    public String aggregateId() {
        return String.valueOf(sellerOrderId);
    }
}
