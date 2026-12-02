package com.justcommit.backend.notification.domain;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum NotificationType {
    // 판매자
    SHIPMENT_BOOKED("택배 예약이 완료됐어요. 기사님이 방문할 예정이니 상품을 준비해 주세요."),
    SELLER_ORDER_PAID("주문이 들어왔어요. 수락해 주세요."),
    SELLER_ORDER_CANCELLED("구매자가 주문을 취소했어요."),
    SELLER_ORDER_ITEM_CANCELLED("구매자가 주문한 상품 일부를 취소했어요."),
    SELLER_ORDER_AUTO_REJECTED("24시간 안에 응답하지 않아 주문이 자동 거절됐어요."),
    PURCHASE_CONFIRMED("구매자가 구매를 확정했어요."),
    SELLER_SHIPMENT_PICKED_UP("택배 수거가 완료됐어요. 이제 구매자가 주문을 취소할 수 없어요."),
    SELLER_SHIPMENT_IN_TRANSIT("상품이 구매자에게 배송 중이에요."),
    SELLER_SHIPMENT_DELIVERED("배송이 완료됐어요. 구매 확정 후 정산이 진행되며, 3일 뒤 자동으로 확정돼요."),
    PRODUCT_APPROVED("검수를 통과해 상품 판매가 시작됐어요."),
    // 반려 사유는 이벤트마다 달라 알림을 만들 때 뒤에 붙인다 (NotificationService)
    PRODUCT_REJECTED("검수에서 반려됐어요."),
    // 관리자 강제 숨김 (#623). 사유는 알림을 만들 때 뒤에 붙인다
    PRODUCT_ADMIN_HIDDEN("운영 정책에 따라 관리자가 상품을 숨겼어요. 구매자에게 보이지 않아요."),
    SELLER_RETURN_REQUESTED("구매자가 반품을 신청했어요. 48시간 안에 승인하거나 거절해 주세요."),
    SELLER_RETURN_AUTO_APPROVED("48시간 안에 응답하지 않아 반품이 자동 승인됐어요."),
    // 반품 배송 수거 (#773)
    SELLER_RETURN_PICKED_UP("반품 상품 수거가 완료됐어요. 곧 판매자님께 배송돼요."),
    // 정산 (#752). %s = 금액 (천 단위 쉼표). 정산금이 음수면 회수 알림으로 금액은 절댓값
    SETTLEMENT_COMPLETED("정산이 완료돼 %s원이 지급됐어요."),
    SETTLEMENT_COLLECTED("정산이 완료돼 판매자 부담금 %s원을 회수했어요."),

    // 구매자
    SHIPMENT_PICKED_UP("택배 수거가 완료됐어요. 상품 확인 후 배송이 시작되며, 이제 주문을 취소할 수 없어요."),
    SHIPMENT_IN_TRANSIT("상품이 배송 중이에요."),
    SHIPMENT_DELIVERED("배송이 완료됐어요."),
    SELLER_ORDER_ACCEPTED("판매자가 주문을 수락했어요. 곧 배송이 시작돼요."),
    SELLER_ORDER_PARTLY_ACCEPTED("판매자가 주문을 수락했어요. 일부 상품은 판매가 거절돼 환불돼요."),
    SELLER_ORDER_REJECTED("판매자가 상품 판매를 거절했어요."),
    SELLER_ORDER_AUTO_CANCELLED("판매자가 24시간 안에 응답하지 않아 주문이 자동 취소됐어요."),
    ORDER_ITEM_AUTO_CONFIRMED("배송 완료 후 3일이 지나 구매가 자동 확정됐어요."),
    RETURN_REJECTED("판매자가 반품을 거절해 구매가 확정됐어요."),
    RETURN_REFUNDED("반품 환불이 완료됐어요."),

    // 관리자 (역할 알림, member_id 없이 recipient_role = ADMIN 1건). %d = 이번에 새로 12시간을 넘긴 검수 건수
    ADMIN_REVIEW_DELAYED("검수 확인이 늦어진 상품이 %d건 있어요. 24시간이 지나면 자동 반려돼요.");

    private final String message;
}
