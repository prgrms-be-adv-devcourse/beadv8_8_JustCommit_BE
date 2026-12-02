package com.justcommit.backend.notification.infrastructure.messaging.event;

// 반품을 누가 결정했나: 판매자 직접(SELLER) · 48시간 무응답 자동 승인(AUTO)
public enum ReturnDecidedBy {
    SELLER,
    AUTO
}
