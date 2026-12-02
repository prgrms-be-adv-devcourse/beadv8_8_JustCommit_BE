# notification 서비스

> 언제 읽나: notification 서비스 코드를 고치거나, 이 서비스가 무엇을 갖고 누구와 통신하는지 확인할 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-03 · 관련: Miro 5 · 10, 노션 기획안 「MSA 분리 지점」

## 하는 일

| 기능 | 내용 |
|---|---|
| 알림 저장 | 주문 · 수락 · 배송 · 취소 · 반품 · 구매 확정 · 정산 · 검수 통과 · 반려 이벤트를 받아 알림 생성 (`event_key`로 한 번만) |
| 실시간 전달 | SSE로 안 읽은 수 전송 (탭 여러 개 모두 수신) |
| 조회 · 읽음 | 목록(`?read=` 필터, 커서 페이지네이션) · 안 읽은 수 · 읽음 · 모두 읽음. 삭제 없음 |

## 소유 테이블

| 테이블 | 설명 |
|---|---|
| `NOTIFICATION` | 알림 (`event_key` UK, `(member_id, is_read, created_at)` 인덱스, 지우지 않고 보관, 검수 알림은 `product_id`로 상품 이동, 역할 알림은 `member_id` 없이 `recipient_role`(`ADMIN`) 1건 · 읽음 공유 · `(recipient_role, is_read, created_at)` 인덱스, Flyway `V1__create_notification.sql` · `V2__add_notification_product_id.sql` · `V3__add_notification_recipient_role.sql`) |

## 외부 API

`notifications` (`?read=`) · `notifications/{id}` · `notifications/unreadCount` · `notifications/subscribe` (SSE) → [외부 API 목록](../reference/external-apis.md)

## 제공하는 내부 API

없음

## 호출하는 내부 API

없음. 알림 문구에 쓰는 상품 요약은 market 이벤트 payload로 받습니다 → [ADR 0038](../decisions/0038-notification-item-summary-in-event-payload.md)

## 발행 이벤트

없음

## 구독 이벤트

| 토픽 | 받아서 하는 일 | 멱등 처리 |
|---|---|---|
| `market.events.v1` | 수락 요청 · 수락 · 거절 · 자동 거절 · 취소 · 구매 확정 · 반품 알림 | `event_key` UK |
| `market.events.v1` `ShipmentStatusChanged` | 가는 길 배송 상태 알림 | `event_key` UK |
| `market.events.v1` `ReturnPickedUp` | 판매자 반품 수거 알림 (반품 배송당 1번, #773) | `event_key` UK (`RETURN_PICKED_UP:{shipmentId}`) |
| `settlement.events.v1` | 정산 완료 알림 | `event_key` UK |
| `product.events.v1` `ProductApproved` | 검수 통과 알림 | `event_key` UK |
| `product.events.v1` `ProductRejected` | 검수 반려 알림 (사유 포함) | `event_key` UK |
| `product.events.v1` `ProductAdminHidden` | 관리자 강제 숨김 알림 (사유 포함, #623) | `event_key` UK (`PRODUCT_ADMIN_HIDDEN:{productId}:{hiddenAt}`) |
| `product.events.v1` `ImageReviewDelayed` | 관리자 검수 지연 알림 (`ADMIN` 역할 알림 1건) | `event_key` UK (`ADMIN_REVIEW_DELAYED:{eventId}`) |

회원 이벤트는 구독하지 않습니다. 그래서 탈퇴한 회원에게 가는 알림도 거르지 않고 저장합니다 (예: 판매자가 탈퇴한 뒤, product가 `MemberWithdrawn`을 받기 전에 검수가 끝나 `ProductApproved` · `ProductRejected`가 오는 경우). 탈퇴한 회원은 알림을 조회할 수 없어 따로 막지 않습니다.

## 스케줄러

SSE 하트비트(30초) → [스케줄러 표](../reference/schedulers.md)

## 정책

노션 「정책 정리」 9절 기준입니다.

| 받는 사람 | 알림 |
|---|---|
| 판매자 | "주문이 들어왔어요. 수락해 주세요" · 24시간 무응답 자동 거절 · 택배 예약 · 수거 · 배송 중 · 배송 완료 · 주문 취소 · 반품 신청 · 반품 48시간 자동 승인 · 반품 수거(반품 배송당 1번) · 정산 완료(금액) · 정산 회수(정산금이 음수, 판매자 부담금) · 검수 통과 · 검수 반려(사유) · 관리자 강제 숨김(사유) |
| 구매자 | 판매자 수락 · 판매자 거절 · 응답이 없어 자동 취소(거절과 구분, 일부 거절은 1건으로 묶음) · 수거 · 배송 중 · 배송 완료 · 자동 구매 확정 · 반품 거절 · 반품 환불 완료 |
| 관리자 (`ADMIN` 역할 알림) | "검수 확인이 늦어진 상품이 {n}건 있어요. 24시간이 지나면 자동 반려돼요." (관리자 목록을 조회하지 않고 1건, 관리자 누구나 보고 읽음은 함께, 반복 알림 없음) |
| 보내지 않음 | 본인이 직접 취소한 건, 판매자 마감 전 재알림 |

SSE: Gateway 경로 타임아웃 끔, Nginx 1시간, 30초 ping.

## 테스트 시나리오

S-A07 · S-H02 ~ S-H04 · S-I01 ~ S-I04 → [테스트 시나리오](../testing/scenarios.md)
