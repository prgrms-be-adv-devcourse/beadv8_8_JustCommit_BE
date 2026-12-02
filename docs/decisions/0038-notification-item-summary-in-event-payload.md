# 0038. 알림 상품 요약은 조회하지 않고 market 이벤트 payload로 받는다

> 상태: ✅ 확정 · 결정일 2026-12-02 · 결정한 사람: 배송 · 인프라 담당 (팀 리뷰)
> 대체: - · 대체됨: -

## 배경

알림에는 「몬스테라 외 1건」 같은 상품 요약이 붙습니다. 배송 · 반품 이벤트(`ShipmentStatusChanged` · `Return*` · `OrderItemCancelled`)는 payload에 상품 요약이나 상품명을 싣지만, 주문 쪽 이벤트는 싣지 않습니다. 대신 notification이 market 내부 API `GET /internal/v1/shipments?sellerOrderIds=`(🟨 제안)로 배송에 저장된 상품 요약을 조회하기로 되어 있었습니다.

이 API는 구현되지 않았고, notification은 임시 구현(`UnavailableShipmentClient`, 항상 503)을 쓰고 있어서 주문 쪽 알림이 상품 요약 없이 나갑니다. 또 배송은 판매자 수락 뒤에 만들어지므로 결제 완료 · 거절 · 취소 시점에는 조회해도 값이 없습니다.

## 결정

내부 API를 만들지 않습니다. notification이 알림을 만드는 market 이벤트는 payload에 상품 요약(`itemSummary`, 주문상품 단위 이벤트는 `productName`)을 싣고, notification은 market을 조회하지 않습니다.

## 고른 이유

- 결제 완료 · 거절 · 취소 시점에도 market이 가진 주문상품으로 바로 만들 수 있습니다.
- 알림을 만들 때 서비스 간 REST 호출이 없어 market 장애가 알림에 번지지 않습니다.
- 배송 · 반품 이벤트와 같은 방식이라 notification의 알림 생성 경로가 하나로 모입니다.
- `PurchaseConfirmed` · `SellerOrderReturned`는 이미 `itemSummary`를 싣고 있습니다.

## 다른 안

| 안 | 버린 이유 |
|---|---|
| market 내부 API로 조회 (기존 🟨 제안) | 배송이 없는 시점의 알림은 값을 못 얻음. 알림마다 REST 호출 · 타임아웃 · 장애 처리가 필요함 |
| notification이 주문 이벤트로 상품 요약을 따로 저장해 두고 씀 | 이벤트 도착 순서에 따라 값이 없을 수 있고, 판매자 주문별 상품 요약 복제본을 notification이 관리해야 함 |

## 영향

- [Kafka 토픽 · 이벤트 표](../reference/kafka-topics.md) 「market 도메인 이벤트」 payload: `SellerOrderPaid` · `SellerOrderCancelled` · `SellerOrderAccepted` · `SellerOrderRejected`에 `itemSummary`, `OrderItemAutoConfirmed`에 `productName`
- [내부 API 목록](../reference/internal-apis.md) · [market](../services/market.md) · [notification](../services/notification.md): `GET /internal/v1/shipments?sellerOrderIds=` 삭제
- 코드(별도 Task): market 이벤트 record에 칸 추가와 `version` 올림, notification 리스너가 payload 값 사용(`PurchaseConfirmed` 포함), `ShipmentQuery` · `ShipmentResult` · `UnavailableShipmentClient` 삭제
