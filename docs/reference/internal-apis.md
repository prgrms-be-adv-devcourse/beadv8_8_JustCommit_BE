# 내부 API 목록

> 언제 읽나: 서비스 간 내부 API의 경로 · 멱등 키를 찾을 때
> 상태: 🟨 제안 · 마지막 수정 2026-12-03 · 관련: Miro 22, API 명세서 (MSA, 개인 노션), 노션 「정책 정리」 1.3 · 3.10

## 목록

공통 규칙 → [서비스 간 REST 규칙](../conventions/internal-api.md). 타임아웃 → [장애 처리 값](../conventions/resilience.md)

| 제공 | API | 부르는 서비스 | 용도 | 멱등 키 | 상태 |
|---|---|---|---|---|---|
| member | `GET /internal/v1/members/{memberId}/account` | payment | 인출 신청 때 계좌 받기: `bankCode`(금융결제원 3자리) · `accountNo`(member가 복호화한 원문) · `accountHolder`. 없는 회원 · 탈퇴 회원은 404 `MEMBER_NOT_FOUND`. `INACTIVE` 회원은 조회 가능. 전송 보호는 아래 참조 | – | ✅ member 구현 · ✅ payment 연동(#387) |
| market | `GET /internal/v1/orders/members/{memberId}/withdrawalCheck` | member | `hasWithdrawalBlocker` + 차단 사유 코드 (`ACTIVE_BUYER_ORDER` 구매자로 진행 중 주문 · `ACTIVE_SELLER_ORDER` 판매자로 진행 중 주문), `details`에 `activeBuyerOrderCount` · `activeSellerOrderCount`. 진행 중: 주문 `PAYMENT_PENDING`, `PAYMENT_PROCESSING`, `REVIEW_REQUIRED`, `PAID` 중 주문상품 `ACCEPT_PENDING`(판매자 수락 대기), `NORMAL`, `CANCEL_PROCESSING`, `REVIEW_REQUIRED`, `RETURN_REQUESTED`, `RETURN_IN_TRANSIT`, `RETURN_PROCESSING`가 있는 주문 | – | ✅ |
| payment | `GET /internal/v1/payments/members/{memberId}/withdrawalCheck` | member | `hasWithdrawalBlocker` + 차단 사유 코드 (`WALLET_BALANCE_REMAINING` 지갑 잔액 남음 · `TRANSACTION_IN_PROGRESS` 진행 중 충전 · 인출 · `SELLER_DEBT_REMAINING` 판매자 미수금 남음), `details`에 `walletBalance` · `hasPendingTransactions` · `outstandingDebt`. 지갑 없는 회원은 200 + `hasWithdrawalBlocker: false` + `blockingReasons: []` | – | ✅ |
| settlement | `GET /internal/v1/settlements/members/{memberId}/withdrawalCheck` | member | `hasWithdrawalBlocker` + 차단 사유 코드 (`INCOMPLETE_SETTLEMENT` 완료되지 않은 정산), `details`에 `incompleteSettlementCount`. 완료되지 않은 정산: 판매자(`sellerId`)의 `PENDING`, `FAILED` 정산 (0원 정산, 음수 정산 포함). 정산 기록이 없는 회원은 200 + `hasWithdrawalBlocker: false` + `blockingReasons: []` | – | ✅ |
| product | `GET /internal/v1/products?ids=` | market | 상품 정보 · 가격 · 판매 상태 일괄 (장바구니 · 주문 · 추천 결과 카드). 응답에 상품 등록 시각 `createdAt`(추천 카드 「3일 전」 표시용). 검수 중 · 반려 상품은 제목 「검수 중인 상품」 · 썸네일 없음 | – | ✅ |
| product | `POST /internal/v1/products/reservations` | market | 상품 예약 (아래 표) | orderId | ✅ |
| payment | `POST /internal/v1/payments` | market | 잔액 차감 (`HOLDING`으로). 같은 orderId로 다시 오면 차감하지 않고 `ALREADY_PAID` | orderId | ✅ |
| payment | `POST /internal/v1/refunds/orderItems/{orderItemId}` | market | 상품 금액 환불 (취소 · 거절 · 반품). 같은 키면 `ALREADY_REFUNDED`로 처음 결과, 확정 실패는 4xx | orderItemId | ✅ |
| payment | `POST /internal/v1/refunds/shippingFees/{sellerOrderId}` | market | 배송비 환불. 같은 키면 `ALREADY_REFUNDED`, 확정 실패는 4xx | sellerOrderId | ✅ |
| payment | `POST /internal/v1/settlementPayouts` | settlement | 정산 지급 (0 이상: 지급, 음수: 판매자 잔액에서 회수 후 미수금). 요청 `sellerOrderId`, `payoutAmount`, `fee`, `shippingFee`, `sellerBurdenAmount`(배송비와 부담금이 없으면 0). 배송비를 `HOLDING` → `REVENUE`로 옮김(이미 옮겼거나 환불됐으면 건너뜀). 검증 실패는 4xx `INVALID_AMOUNT`, 다시 보내도 실패 | settlementId | ✅ |
| payment | `POST /internal/v1/settlementPayouts/ledgers` | settlement | 정산 대사용 원장 조회 (읽기 전용, 지갑 잠금 없음). 요청 `settlementIds` 1~100개(비었거나 null이거나 넘치면 400 `INVALID_FIELD_ERROR`, 중복은 하나로). `ref_type`이 `SETTLEMENT`, `SETTLEMENT_FEE`, `SETTLEMENT_COLLECTION`, `SELLER_BURDEN`이고 `ref_id`가 settlementId인 행을 지갑 조건 없이 한 번에 조회(예상 밖 지갑에 기록된 행도 포함). 응답 `data.ledgers`는 settlementId별 행 목록 `[{walletId, walletType, memberId, refType, status, amount, occurredAt}]`(`memberId`는 시스템 지갑이면 null, `status`는 `IN`/`OUT`, `occurredAt`은 `ref_occurred_time`), 행이 없는 정산은 빈 목록 | – | ✅ |
| market | `GET /internal/v1/sellerOrders/settlementTargets?from=&to=&cursor=&size=` | settlement | Market ↔ Settlement 대사용 정산 대상 판매자 주문 조회 (읽기 전용). 대상: `confirmed_at`(판매자 주문 종료 시각, 정산 이벤트를 발행할 때만 기록)이 `from` 이상 `to` 미만인 판매자 주문. 모두 취소된 판매자 주문은 이벤트도 `confirmed_at`도 없어 나오지 않음. `from`, `to`는 ISO 시각(`2026-11-26T00:00:00`, 필수), `cursor`는 앞 페이지 응답의 `nextCursor` 문자열을 그대로 넘김(생략하면 처음부터, 형식 `{confirmedAt ISO}_{sellerOrderId}` · 부르는 쪽은 만들거나 풀지 않음), `size`는 1~100(생략하면 100), (confirmedAt, sellerOrderId) 오름차순. `size`가 범위 밖이거나 `from`이 `to`보다 늦거나 `cursor` 형식이 틀리면 400 `INVALID_FIELD_ERROR`. 응답 `data.items[{sellerOrderId, sellerId, type, saleAmount, shippingFee, sellerBurdenAmount, confirmedAt}]`, `data.nextCursor`(마지막 페이지면 null). `type`과 금액은 정산 이벤트와 같은 계산(`SellerOrderSettlementAmounts`): `PURCHASE_CONFIRMED`는 `PurchaseConfirmed`의 판매액, 배송비, 판매자 부담금(완료된 반품 배송비 합), `RETURNED`는 `SellerOrderReturned`와 같이 판매액 0, 배송비 0, 판매자 부담금 = 완료된 반품 배송비 합 + 원래 배송비. 커밋된 행만 보이므로 부르는 쪽은 `to`를 현재 시각보다 여유 있게 잡음 | – | ✅ |
| settlement | `GET /internal/v1/settlements/sellerOrders/{sellerOrderId}` | market | 정산 완료 시각. 응답 `sellerOrderId`, `settledAt`(정산 지급 완료 시각, 정산이 없거나 지급 전이면 null) | – | ✅ |
| ai | `POST /internal/v1/ai/admin/reindex?target=SPECIES` | 운영자 | 품종 재임베딩: 문서 해시가 바뀐 품종만 임베딩해 `species_vector_store`에 upsert, 프로필에 없는 벡터는 삭제. 응답 `total` · `embedded` · `skipped` · `deleted`. 다시 불러도 결과가 같음 | – | ✅ |
| ai | `POST /internal/v1/ai/admin/reindex?target=PRODUCT` | 운영자 | 상품 재임베딩 (#298): 문서 값이 있고 삭제되지 않은 상품을 모두 맞춤(문서 해시가 바뀐 것만 임베딩). 응답 `total` · `embedded` · `skipped`. 다시 불러도 결과가 같음. 임베딩 실패로 DLT에 간 상품을 맞출 때 | – | ✅ |
| ai | `POST /internal/v1/recommendations/cart` | market | 장바구니 추천. 요청: 장바구니 상품 ID, 최근 구매 확정 상품 ID(`orders_item.status = CONFIRMED`, 최근 90일, 최신순 최대 20개. 기준 시각은 `SellerOrder.confirmedAt`(최근 90일 · 최신순). 주문상품별 확정 시각이 없어, 판매자 주문의 상품이 모두 확정되기 전(배송 완료 후 최대 3일, 자동 확정 때까지)의 `CONFIRMED` 주문상품은 빠짐). 응답: 추천 상품 ID + 추천 이유(카드 정보 · 본인 상품 · 구매 불가 상품 제외는 market). 형식: 요청 `{cartProductIds, purchasedProductIds, size}`(market은 화면 `size`의 2배, 최대 20을 보냄), 응답 `data.items[{productId, reason}]`(추천 순서대로) → [ADR 0021](../decisions/0021-product-event-payload-ai-snapshot.md) | – | ✅ |

판매 완료 · 결제 전 예약 해제 · 판매 재개는 내부 API가 아니라 market 이벤트입니다 → [Kafka 토픽 표](kafka-topics.md), [ADR 0016](../decisions/0016-product-sale-events-from-market.md). product → ai 호출은 없습니다 (상품 의미 검색은 챗봇이 맡고, 상품 글은 상품 이벤트 payload v3로 받음). ai는 상품 정보를 이벤트로 받아 ai → product 호출도 없습니다 → [ADR 0021](../decisions/0021-product-event-payload-ai-snapshot.md). 계좌 변경 때 다른 서비스 확인 호출은 없습니다 (노션 2.3).

**계좌 조회 전송 보호**

현재 운영 배포 정의(`docker-compose.app.yml`)에서 payment는 같은 앱 서버의 member로 내부 HTTP 요청을 보냅니다. member는 `X-Internal-Key`를 검사하고, 외부 Gateway는 `/internal/**`를 라우팅하지 않아 404를 반환합니다. ✅ 현재 배치에서는 서비스 간 HTTPS와 계좌 응답 암호화를 추가하지 않습니다. 배치나 네트워크 경계가 바뀌면 재검토합니다 → [ADR 0039](../decisions/0039-member-account-transport.md).

**상품 예약** `POST /internal/v1/products/reservations` 규칙 (노션 3.10):

| 항목 | 내용 |
|---|---|
| 요청 | 본문 `orderId`, `items[{productId, expectedPrice}]` (상품마다 주문서 가격, 같은 상품 두 번은 400). 헤더 `Idempotency-Key` = orderId (없거나 다르면 400) |
| 성공 | 모든 상품이 구매 가능하고 가격이 모두 같을 때만 `PAYMENT_PENDING`으로 바꾸고 orderId 기록 (전부 아니면 전무) |
| 가격 다름 | 하나라도 다르면 아무것도 예약하지 않고 409 `PRICE_CHANGED` |
| 구매 불가 | 하나라도 예약할 수 없으면 아무것도 예약하지 않고 409 `PRODUCT_NOT_RESERVABLE` |
| 같은 orderId로 다시 | 이미 이 주문이 잡은 상품이면 성공 (상태 그대로) |
| 다른 orderId가 잡은 상품 | 409 `PRODUCT_NOT_RESERVABLE`. "구매 가능" 조건을 건 UPDATE 한 번이라 동시에 잡아도 한 주문만 성공 |
| 해제된 orderId | `product_reservation`(orderId 기본키)이 `RELEASED`면 409 `RESERVATION_RELEASED`. 예약 · 해제 모두 이 행을 잠그고 처리 |
| 응답 타임아웃 | market은 다시 호출하지 않고 주문을 실패로 끝냄 (`market.order-failed.v1`) |
