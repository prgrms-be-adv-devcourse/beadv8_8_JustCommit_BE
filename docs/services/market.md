# market 서비스

> 언제 읽나: market 서비스 코드를 고치거나, 이 서비스가 무엇을 갖고 누구와 통신하는지 확인할 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-03 · 관련: Miro 5 · 13, 노션 기획안 「MSA 분리 지점」

## 하는 일

market 서비스가 맡는 기능입니다. 시간 · 횟수 같은 값은 「정책」에 있습니다.

| 기능 | 내용 |
|---|---|
| 장바구니 | 담기 · 빼기 · 조회, 장바구니 추천(ai 호출) |
| 주문 · 결제 | 배송비 계산 · 주문 생성 · 결제 Saga 지휘 → [주문 · 결제 흐름](../flows/order-payment.md) |
| 판매자 수락 · 거절 | 결제 후 판매자가 수락하거나 상품을 골라 거절, 기한 안에 응답이 없으면 자동 거절. 수락해야 배송 생성 → [정책](#정책) |
| 배송 | 택배 예약 · 취소 큐, 택배사 웹훅 상태 반영, 지역 구분 배송비 요금표 |
| 취소 · 반품 | 수거 전 취소, 반품 신청 · 승인 · 거절 → [취소 · 환불 흐름](../flows/cancel-refund.md) |
| 구매 확정 · 리뷰 | 직접 · 자동 구매 확정, 판매자 평가 리뷰 → [정책](#정책) |

market은 K3s에 파드 2개로 뜨고, 두 파드가 같은 market DB를 씁니다.

## 소유 테이블

market 서비스가 소유하는 테이블입니다 (market DB).

| 테이블 | 설명 |
|---|---|
| `CART` | 장바구니 |
| `ORDERS` | 구매자 주문 |
| `SELLER_ORDER` | 판매자별 주문 (배송비 · 배송 단위 · `confirmedAt`, 결제 완료 시각 `paid_at`(재결제면 재결제 완료 시각, 수락 마감의 기준, Flyway V9), 정산 대상 조회 인덱스 `idx_seller_order_confirmed_at_id (confirmed_at, id)`(Flyway V15)) |
| `ORDERS_ITEM` | 주문상품 (`ACCEPT_PENDING` · `NORMAL` · `CANCEL_PROCESSING`, `CANCELLED`, `REVIEW_REQUIRED`, 반품 `RETURN_REQUESTED`, `RETURN_IN_TRANSIT`, `RETURN_PROCESSING`, `RETURNED` 등, 환불 Saga 복구용 `attempt_count`, `attempted_at`, `last_error`, 취소 사유 `cancel_reason`(`BUYER`, `SELLER`, `AUTO`, Flyway V9)) |
| `SHIPMENT` | 배송 (방향 `direction`: 가는 길 `OUTBOUND` / 반품 `RETURN`, 가는 길만 판매자 주문당 1개(부분 유니크 인덱스, Flyway V10), 택배 예약 · 취소 큐용 `next_attempt_at` · `attempt_count` · `last_error`, 취소 누른 시각 `cancel_requested_at`, 택배 예약 첫 요청 본문 암호문 `booking_request`(Flyway V14, market 전용 키 `MARKET_BOOKING_REQUEST_KEY`, 예약 · 취소로 큐를 떠나면 비움)) |
| `SHIPMENT_CANCEL_RESULT` | 택배 취소 결과 (배송 · 판매자 주문 · 취소됨 / 취소 불가 · 시각). 택배 취소 큐가 쓰고 주문 Saga 복구가 읽어 환불 · 되돌림 → [ADR 0026](../decisions/0026-courier-cancel-queue-and-distance-judgment.md) |
| `RETURN_REQUEST` | 반품 신청 (주문상품당 1건 `order_item_id` UK, 반품 사유 `reason`, 직접 작성 내용 `reason_detail`, 상태 `REQUESTED`, `APPROVED`, `REJECTED`, `COMPLETED`, 결정한 쪽 `decided_by`, 반품 배송비 `return_shipping_fee`, 반품 배송 `shipment_id`, Flyway V10) |
| `SHIPPING_FEE_TABLE` | 배송비 요금표 (택배사가 준 요금표 전체를 버전마다 한 행, 버전 `version` UK, 기본 `base_fee`, 제주 할증 `jeju_surcharge`, 도서산간 할증 `remote_surcharge`, 우편번호 구간 `jeju_zipcodes` · `remote_zipcodes`(jsonb), 택배사 변경 시각 `courier_updated_at`, Flyway V11) |
| `SHEDLOCK` | ShedLock 잠금 (한 번만 할 스케줄러 작업을 파드 한 곳에서만, 지금은 요금표 버전 대사, Flyway V12) |
| `REVIEW` | 리뷰 (판매자 주문당 1건 `seller_order_id` UK · 외래 키 없음, 작성 때 복사한 `order_id` · `buyer_id` · `seller_id`, 별점 `rating` numeric(2,1), 삭제 시각 `deleted_at`(소프트 삭제, 행이 남아 다시 쓸 수 없음), Flyway V13) |
| `REVIEW_TAG` | 리뷰 태그 (`review_id` + `tag` 복합 PK, `review_id` 외래 키, Flyway V13) |
| `MEMBER_REPLICA` | 회원 복제본 (닉네임 · 권한 · 판매자 여부 · 탈퇴 표시 · 마지막 이벤트 시각) + 판매자 배송지 목록 암호문 그대로 · 마지막 주소 이벤트 시각 (Flyway V4). 주소가 먼저 오면 회원 칸이 빈 행이 생김 |
| `OUTBOX_EVENT` | 발행 대기 이벤트 (`common-messaging-outbox`, Flyway V3) |

## 외부 API

market 서비스가 제공하는 외부 API입니다 (경로 앞 `/api/v1` 생략).

`cart` · `cart/items` · `cart/items/prices` · `cart/items/{productId}` · `cart/recommendations` · `orders/shippingFees` · `orders/cart` · `orders/{id}/pay` · `orders/{id}/cancel` · `orders/items/{id}/cancel` · `orders/items/{id}/confirm` · `orders` · `orders/{id}` · `orders/seller` · `orders/seller/{id}` · `orders/seller/{id}/accept` · `orders/seller/{id}/reject` · `orders/seller/{sellerOrderId}/shipment` · `orders/{orderId}/sellerOrders/{sellerOrderId}/shipment` · `orders/seller/{sellerOrderId}/items/{orderItemId}/returnShipment` · `orders/{orderId}/items/{orderItemId}/returnShipment` · `orders/items/{id}/return` · `orders/items/{id}/return/approve` · `orders/items/{id}/return/reject` · `webhooks/courier` · `reviews` · `reviews/summary` · `reviews/me` · `reviews/{reviewId}` · `reviews/writable` · `reviews/orders/{orderId}` → [외부 API 목록](../reference/external-apis.md)

## 제공하는 내부 API

market 서비스가 다른 서비스에 제공하는 내부 API입니다.

| API | 부르는 서비스 | 상태 |
|---|---|---|
| `GET /internal/v1/orders/members/{memberId}/withdrawalCheck` | member (탈퇴 확인) | ✅ 확정 |
| `GET /internal/v1/sellerOrders/settlementTargets` | settlement (Market ↔ Settlement 대사) | ✅ 확정 |

상세 → [내부 API 목록](../reference/internal-apis.md)

## 호출하는 내부 API

market 서비스가 부르는 다른 서비스의 API입니다.

| 대상 | 용도 | 멱등 키 |
|---|---|---|
| product | 상품 조회 · 예약(`expectedPrice`). 판매 완료 · 예약 해제 · 판매 재개는 이벤트 → [ADR 0016](../decisions/0016-product-sale-events-from-market.md) | orderId |
| payment | 결제(잔액 차감) · 상품 환불 · 배송비 환불 | orderId / orderItemId / sellerOrderId |
| settlement | 정산 완료 시각 조회 | – |
| ai-service | 장바구니 추천 (실패 · 타임아웃이면 빈 목록 → [타임아웃 · 재시도](../conventions/resilience.md)) | – |
| 택배사 (404-express) | 택배 예약 · 취소 · 요금표 조회 · 배송 조회 (외부 그룹, 서킷 없음) | `courierOrderNo` |

## 발행 이벤트

market 서비스가 발행하는 Kafka 이벤트입니다. 모두 Outbox로 발행하는 것이 목표이고, 지금 상태는 표의 「발행 방식」 칸을 따릅니다.

| 토픽 | 이벤트 | 발행 방식 |
|---|---|---|
| `market.events.v1` | `SellerOrderPaid` · `SellerOrderAccepted` · `SellerOrderRejected` · `SellerOrderCancelled` · `OrderItemCancelled` · `PurchaseConfirmed` · `OrderItemAutoConfirmed` · `ShipmentStatusChanged` · `ReturnRequested` · `ReturnApproved` · `ReturnRejected` · `ReturnPickedUp` · `SellerOrderReturned` · `OrderItemReturned` | ✅ Outbox (#277 B). `ShipmentPickedUp`은 삭제 (배송비는 `PurchaseConfirmed.shippingFee`로). `SellerOrderAccepted` · `SellerOrderRejected`는 수락, 거절, 자동 거절 트랜잭션에서 판매자 주문당 1건 (#288). `ReturnRequested`는 반품 신청 트랜잭션에서 1건 (#382). `ReturnApproved`, `ReturnRejected`는 반품 승인(자동 승인 포함), 거절 트랜잭션에서 1건, `PurchaseConfirmed`, `SellerOrderReturned`는 판매자 주문 종료 판정에서 판매자 주문당 1건 (#383). `OrderItemReturned`는 반품 환불 확정 트랜잭션에서 주문상품당 1건 (#384). `ReturnPickedUp`은 반품 배송 수거 웹훅 트랜잭션에서 반품 배송당 1건 (#773) |
| `market.order-paid.v1` · `market.order-expired.v1` · `market.order-failed.v1` · `market.order-item-cancelled.v1` | product에 판매 완료 · 결제 전 예약 해제 · 판매 재개 (키 `orderId`). 판매 재개는 환불 성공 뒤, 전체 취소도 주문상품마다, `reason`은 `BUYER`, `SELLER`(판매자 거절), `AUTO`(자동 거절) | ✅ Outbox (#277 A) |
| `market.order-item-returned.v1` | 반품 환불 뒤 판매 재개 | ✅ Outbox (#384) |

상세 → [Kafka 토픽 표](../reference/kafka-topics.md)

## 구독 이벤트

market 서비스가 받는 Kafka 이벤트입니다.

| 이벤트 | 받아서 하는 일 | 멱등 처리 |
|---|---|---|
| `member.events.v1` | `MEMBER_REPLICA` 저장 · 갱신 · 탈퇴 표시 (행은 지우지 않음). 장바구니는 만들지 않음 (처음 쓸 때 토큰의 memberId로 생성) | memberId upsert, `occurredAt`이 저장된 값보다 늦을 때만 반영 (중복 · 역순 · 탈퇴 선도착 무시) |
| `member.address.events.v1` | 판매자 배송지 목록을 복호화해 복호화한 `memberId`가 이벤트의 `memberId`와 같은지 확인한 뒤, 받은 암호문 그대로 `MEMBER_REPLICA`에 저장 (목록 통째 교체). 다르면 저장하지 않음 | memberId upsert, 저장된 주소 이벤트 시각보다 새로운 경우에만 반영 (같은 시각 무시, 회원 이벤트 시각과 따로 비교). 탈퇴한 행은 저장하지 않음 |

## 스케줄러

market 서비스의 스케줄러: 결제 대기 만료 · 수락 자동 거절 · 반품 자동 승인 · 자동 구매 확정 · 택배 예약 큐 · 택배 취소 큐 · Saga 복구 · 요금표 버전 대사 · Outbox 재전송. 주기 · 도구는 → [스케줄러 표](../reference/schedulers.md)

## 정책

market 서비스의 업무 규칙입니다. 노션 「정책 정리」 6 · 7 · 8 · 11절 기준이고, 이 표의 시간 값이 원본입니다.

| 주제 | 규칙 |
|---|---|
| 배송비 | 판매자 주문 1건당 1회. 지역 구분 요금(크기 무시): 기본 + 지역 할증 하나, 배송지 우편번호가 도서산간 구간이면 도서산간 할증, 아니고 제주 구간이면 제주 할증, 아니면 0(구간 양끝 포함, 제주 안 섬은 도서산간 할증만). 요금표는 market 안에 두고 가장 높은 버전으로 계산, 404-express가 바꾸면 웹훅 → 새 요금표를 버전과 함께 저장(같거나 낮은 버전은 무시) + 버전 대사(주기 → [스케줄러 표](../reference/schedulers.md)). 새 요금표는 받은 뒤 생성되는 주문부터. 요금표를 한 번도 받지 못했으면 3,000원 + 경고 로그 |
| 배송비 조작 방지 | 주문서는 배송비 미리 계산(`orders/shippingFees`)으로 주문 생성과 같은 계산 값을 받아 보여 줌. 주문 생성 때 서버가 배송지로 직접 계산하고, 프론트가 본 금액(`expectedShippingFee`, 선택 · 없으면 비교 안 함)과 다르면 409 `SHIPPING_FEE_CHANGED`(주문 안 만듦). 저장한 배송비는 결제 대기(`PAYMENT_PENDING`) 중 안 바뀜 |
| 회원 정보 | 닉네임 · 탈퇴 여부는 member를 부르지 않고 `MEMBER_REPLICA`에서 읽음. 탈퇴 표시면 「탈퇴한 회원」, 복제본이 아직 없으면 「알 수 없는 회원」(임시 문구, 장바구니 · 주문을 막지 않음). 탈퇴한 회원의 주문 생성은 403 `WITHDRAWN_MEMBER` (2차 방어, 1차는 Gateway 토큰 폐기). 복제본이 없는 회원은 탈퇴로 보지 않음. 판매자 탈퇴 여부 `sellerWithdrawn`(내 리뷰 · 작성 가능한 주문 · 주문별 리뷰 상태 · 구매자 주문 상세)도 같은 복제본의 탈퇴 표시로 판단(닉네임으로 판단하지 않음, 복제본이 없으면 false). 화면은 이 값으로 탈퇴한 판매자의 상점 링크를 숨김 → [외부 API](../reference/external-apis.md) |
| 판매자 배송지 | 택배 보내는 사람 주소는 member를 부르지 않고 `MEMBER_REPLICA`의 판매자 배송지 암호문을 쓸 때만 복호화해 읽음 (평문을 DB에 저장하지 않음). 택배 예약 본문 `booking_request`는 member가 풀 수 없게 market 전용 키로 암호화함. 탈퇴 이벤트 반영 후에는 회원 복제본에 주소 암호문이 남지 않으며, 늦게 도착한 주소 이벤트로 다시 저장되지 않는다 |
| 결제 대기 (`PAYMENT_PENDING`) | 주문 생성 시각부터 10분. 예치금이 충분하면 바로 결제, 부족하면 결제 대기. 결제할 때 market이 만료 시각을 직접 확인해 지났으면 거절(`PAYMENT_WINDOW_EXPIRED`), 만료 스케줄러는 지난 주문 만료 · 예약 해제 뒷정리만. 결제를 부른 뒤 결과를 반영하기 전까지는 결제 처리 중(`PAYMENT_PROCESSING`)이라 만료하지 않음 |
| 결과 불명 복구 | 결제 · 취소 · 환불 결과를 모르면 Saga 복구가 같은 멱등 키로 다시 요청 (결제 orderId · 주문상품 환불 orderItemId · 배송비 환불 sellerOrderId). 취소 · 환불은 주문상품을 「취소 중」으로 두고 환불이 확정된 뒤 취소 완료 · 판매 재개 이벤트. 5번 안 되면 `REVIEW_REQUIRED` → [주문 · 결제](../flows/order-payment.md#멈춘-주문-복구), [결제 확인 필요 주문 처리](../infra/payment-review-runbook.md) |
| 판매자 수락 | 결제 후 `ACCEPT_PENDING`. 수락 = 남은 주문상품 `NORMAL` + 수락된 주문상품만 담은 배송 `READY`. 거절 = 판매자 주문 › 상품 트리에서 체크한 주문상품만 `CANCELLED` · 환불(사유 없음), 나머지는 수락. 거절 환불은 배송이 없어 택배사를 부르지 않고 바로 하고, 판매 재개 사유는 `SELLER`(결과를 모르면 Saga 복구가 `cancel_reason`으로 이어감). 전부 거절이면 배송 없음 + 배송비 환불. 수락, 거절, 구매자 취소는 주문 → 판매자 주문 순으로 잠가 하나씩 처리하고, 수락 대기 주문상품이 남지 않았으면 늦게 온 수락, 거절은 409 `SELLER_ORDER_NOT_ACCEPTABLE`. 판매자 주문 응답의 수락 마감 `acceptDeadline` = 결제 완료 시각 + 24시간(수락 대기가 남았을 때만). 결제 완료 시각(재결제면 재결제 완료 시각)부터 24시간 무응답이면 남은 주문상품 모두 자동 거절(판매 재개 사유 `AUTO`, 거절과 같이 바로 환불, 전부 취소 흐름이면 배송비 환불, 결제 완료 시각이 없는 판매자 주문은 제외). 마감 전 재알림 없음. 수락, 거절, 구매자 취소와 자동 거절이 겹치면 먼저 주문을 잠근 쪽이 처리하고, 늦은 수락, 거절은 409 `SELLER_ORDER_NOT_ACCEPTABLE`, 자동 거절은 건너뜀(수락 API에 마감 검사 없음) |
| 판매 내역 | 판매자에게는 결제 완료 이후 주문(`PAID`, `CANCELLED`, `COMPLETED`)만 보임. `CANCELLED`는 결제 후 취소만 있음. 결제 대기, 결제 처리 중, 결제 실패, 만료, 확인 필요 주문은 목록에서 빠지고 상세는 404. 판매 상세의 구매자 닉네임은 「회원 정보」 규칙을 따름. 판매 목록의 반품 진행 상태(`returnStatus`)는 반품 신청 상태가 아니라 주문상품 상태로 정함: 반품 신청의 `APPROVED`는 반품 배송 중과 판매자 도착을 함께 덮어 구분할 수 없고, 주문상품은 목록이 이미 한 번에 읽어 쿼리가 늘지 않음 (필드 → [외부 API](../reference/external-apis.md)) |
| 배송 상태 | `READY`(택배사가 예약을 거절하면 `REVIEW_REQUIRED`, 화면 · 주문 모듈에는 `READY`로 보임) → `BOOKED`(화면 "픽업 대기") → `CANCEL_LOCKED`(기사 수거지 2km 안, 화면 "취소 불가") → `PICKED_UP` → `IN_TRANSIT` → `DELIVERED`, 취소 `CANCEL_PENDING` → `CANCELLED`. 앞으로만 감 (이전 · 같은 상태 웹훅 무시), 단계별 시각 저장 |
| 택배 예약 | 수락 후 택배 예약 큐가 예약. 일시적 실패(5xx · 408 · 429 · 시간 초과)와 설정 문제(401 · 404)는 포기 없이 재시도 (주기 → [스케줄러 표](../reference/schedulers.md)). 다시 보내도 같은 거절(400 · 409 `IDEMPOTENCY_KEY_REUSED` · `READY`인데 409 `ORDER_ALREADY_CANCELLED`)이면 `REVIEW_REQUIRED`로 멈추고 알림, 고친 뒤 `READY`로 되돌림 → [확인 필요 배송 처리](../infra/shipment-review-runbook.md). 예약 중 구매자가 취소해 `ORDER_ALREADY_CANCELLED`면 택배 취소 큐가 `CANCELLED`로 맞춤. 멱등 키 `courierOrderNo = shipment-{배송 생성일 yyyyMMdd}-{배송ID 6자리}`, 반품도 새 배송 행이라 겹치지 않음. 예: `shipment-20261112-000123`. 송장번호는 택배사가 발급(404 + 9자리), 예약 응답을 놓치면 웹훅 값으로 채움. 상품 요약은 첫 상품명 또는 「첫 상품명 외 N건」(알림 · 운송장). 10분 넘게 `READY`이거나 `REVIEW_REQUIRED`가 생기면 팀 메신저로 한 번 (판매자 지연 알림 없음). 보내는 사람은 판매자 기본 배송지. 첫 시도 직전에 그때의 기본 주소로 만든 본문을 `booking_request`에 암호화해 저장 · 커밋하고, 재시도는 같은 본문을 보냄 — 그사이 판매자가 배송지를 바꿔도 같은 멱등 키에 같은 본문이라 409 `IDEMPOTENCY_KEY_REUSED`가 나지 않음 (#672). 수락 당시 고른 주소 고정은 #283 · 배송 담당과 협의. 판매자 배송지를 쓸 수 없으면(복제본 · 암호문 · 기본 주소 없음) 예약을 보류하고 `READY`로 둠 |
| 취소 | 구매자는 판매자 수락 전에는 언제든 즉시 취소. 수락 뒤 `READY`(`REVIEW_REQUIRED` 포함) · `BOOKED`는 `CANCEL_PENDING` 기록 → 택배 취소 큐가 택배사에 보내고 택배사가 누른 시각의 기사 거리로 판정 (2km 안이면 취소 불가, 잠금 직후 30초 유예), `CANCEL_LOCKED` 이후는 취소 불가 → [취소 · 환불](../flows/cancel-refund.md) |
| 구매 확정 | 배송 완료 후 주문상품별 확정, 배송 완료(`DELIVERED`) 시각부터 72시간 뒤 자동 구매 확정. 판매자 주문이 끝나면 정산 이벤트 |
| 반품 | 배송 완료(`DELIVERED`) 시각부터 72시간 안에 반품 신청, 판매자 귀책만. 반품 신청 시각부터 48시간 무응답이면 자동 승인, 거절이면 그 주문상품을 바로 구매 확정. 구매 · 판매 상세는 주문상품마다 반품 단계 시각을 보여 줌(새 칼럼 없이 반품 신청 · 반품 배송에서 읽음, 필드 → [외부 API](../reference/external-apis.md)) → [취소 · 환불](../flows/cancel-refund.md#반품-환불) |
| 리뷰 | 판매자 평가, 판매자 주문 1건당 1번, 그 판매자 주문의 구매자만. 구매 확정 시각(`SellerOrder.confirmedAt`)이 있고 구매 확정된 주문상품(`CONFIRMED`)이 1개 이상이어야 씀 (`confirmedAt`은 판매자 주문 종료 판정이 기록해 전부 반품돼도 채워지므로, 전부 반품이면 쓸 수 없음). `confirmedAt`부터 3일(72시간) 안, 정확히 72시간째부터 쓸 수 없음. 별점 0.5~5.0(0.5 단위) · 글 앞뒤 공백을 빼고 10~300자 필수(뺀 값을 저장) · 태그 5종 0개 이상(이름 문자열만, 같은 태그 중복 불가) · 사진 없음. 동시에 써도 `seller_order_id` 유니크로 1건만. 수정 불가, 리뷰 작성 시각부터 3일(72시간) 안 작성자 본인만 삭제 가능, 정확히 72시간째부터 불가(소프트 삭제, 다시 쓰기 불가, 동시 삭제는 한 요청만 성공). 판매자 상점 · 받은 리뷰에 평균 별점(소수 첫째 자리 `HALF_UP`, 0건이면 없음) · 리뷰 수 · 별점별 개수(0.5 ~ 5.0 0.5 단위 10구간) · 태그별 개수(5종) 집계. 삭제한 리뷰는 목록 · 모든 집계에서 빠지고, 없는 구간 · 태그는 0 |
| 택배 웹훅 | `POST /api/v1/webhooks/courier`, Gateway 경유 공개 경로(타임아웃 5초), `X-Api-Key`. 모르는 주문번호 · 상태는 로그만. 택배사는 실패하면 1분 → 5분 → 30분 → 2시간 → 6시간(최대 5회) 재전송, 4xx는 다시 보내지 않음(키 불일치 401은 바로 포기). 예약 취소가 끝나면 `CANCELLED` 웹훅, 요금표를 바꾸면 요금표 변경 웹훅(`status` `SHIPPING_FEES_CHANGED`, 주문번호 · 송장번호 없이 요금표 전체, 같거나 낮은 버전도 200). 배송 상태 웹훅에 주문번호 · 송장번호가 없거나 요금표가 빠지면 400 |
| 모의 택배사 (404-express) | 택배 예약 → 수거 → 배송 중 → 배송 완료 자동 진행 (기본 180 · 120 · 120초, 시연 때 `.env`로 줄임, 배포하면 기본값으로 돌아가 수동 설정). 같은 서버 내부망, 포트 외부 미개방 |
| 하지 않는 것 | 판매자 취소 기능 없음 (수락 · 거절로 대신, grilling 11/4 팀 결정) · 반품 사진 안 받음 (grilling 11/4 Q4) · 판매자 반품 검수 없음 · 단순 변심 반품 불가 · 거절 사유 안 받음 · 수락 마감 전 재알림 없음 · 크기별 배송비 없음 · 날씨 · 계절 배송 제한 없음 · 신고 · 제재 · 쿠폰 · 경매 · 가격 제안 · 찜(인기순) 없음 · 확장 화면은 판매자 상점(리뷰 · 판매 상품)만 |

## 테스트 시나리오

market 서비스 관련 시나리오 ID입니다.

S-A07 · S-D01 ~ S-D18 · S-E01 ~ S-E10 · S-F01 ~ S-F06 · S-G02 → [테스트 시나리오](../testing/scenarios.md)
