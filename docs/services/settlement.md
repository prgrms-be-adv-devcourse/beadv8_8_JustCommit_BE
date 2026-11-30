# settlement 서비스

> 언제 읽나: settlement 서비스 코드를 고치거나, 이 서비스가 무엇을 갖고 누구와 통신하는지 확인할 때
> 상태: ✅ 확정 · 마지막 수정 2026-11-30 · 관련: Miro 5, 노션 기획안 「MSA 분리 지점」

## 하는 일

| 기능 | 내용 |
|---|---|
| 정산 생성 | 판매자 주문이 끝나면(모든 상품이 구매 확정 또는 반품 완료) 판매자 주문 단위로 1번. 정산금 = 판매액 - 수수료 - 판매자 부담금 |
| 정산 지급 | 10초 큐가 `PENDING` 정산을 건별로 payment에 지급 · 회수 → [구매 확정 → 정산](../flows/confirm-settlement.md) |
| 정산 대사 | 매일 정산과 payment 정산 원장을 비교해 대사 불일치를 기록 → [구매 확정 → 정산](../flows/confirm-settlement.md#정산-대사) |
| 판매자 주문 대사 | 매일 market의 종료된 판매자 주문과 정산을 sellerOrderId로 비교해 판매자 주문 대사 불일치를 기록 → [구매 확정 → 정산](../flows/confirm-settlement.md#판매자-주문-대사) |
| 조회 · 리포트 | 판매자 정산 내역, 수수료 · 배송비 · 정산금 리포트 |

## 소유 테이블

| 테이블 | 설명 |
|---|---|
| `SETTLEMENT` | 정산 (`sellerOrderId` UK, `PENDING` / `COMPLETED` / `FAILED`, 음수 가능, `shipping_fee` 배송비: 옛 토픽 `market.purchase-confirmed.v1`로 만든 예전 정산은 null, `seller_order_closed_at` 판매자 주문 종료 시각: Flyway V9 이전 정산은 null) |
| `MEMBER_REPLICA` | 회원 복제본 |
| `OUTBOX_EVENT` | 발행 대기 이벤트 (`common-messaging-outbox`, Flyway V5) |
| `SETTLEMENT_RECONCILIATION_MISMATCH` | 대사 불일치 (미해결 행에만 유니크, Flyway V6) |
| `SETTLEMENT_RECONCILIATION_RUN` | 정산 대사 실행 이력 (Flyway V7) |
| `SHEDLOCK` | 정산 대사, 판매자 주문 대사 잠금 (Flyway V8) |
| `SELLER_ORDER_RECONCILIATION_MISMATCH` | 판매자 주문 대사 불일치 (미해결 행에만 유니크, Flyway V10) |
| `SELLER_ORDER_RECONCILIATION_RUN` | 판매자 주문 대사 실행 이력 (Flyway V11) |

## 외부 API

`settlements` → [외부 API 목록](../reference/external-apis.md)

## 제공하는 내부 API

| API | 부르는 서비스 | 상태 |
|---|---|---|
| `GET /internal/v1/settlements/seller-orders/{sellerOrderId}` | market | 🟨 제안 |
| `GET /internal/v1/settlements/members/{memberId}/withdrawalCheck` | member (탈퇴 확인) | ✅ 확정 |

상세 → [내부 API 목록](../reference/internal-apis.md)

## 호출하는 내부 API

| 대상 | 용도 | 멱등 키 |
|---|---|---|
| payment | 정산금 지급 (`POST /internal/v1/settlementPayouts`) | settlementId |
| payment | 정산 대사용 정산 원장 조회 (`POST /internal/v1/settlementPayouts/ledgers`) | – (조회) |
| market | 판매자 주문 대사용 정산 대상 판매자 주문 조회 (`GET /internal/v1/sellerOrders/settlementTargets`) | – (조회) |

## 발행 이벤트

| 토픽 | 이벤트 |
|---|---|
| `settlement.events.v1` | `SettlementCompleted` |

상세 → [Kafka 토픽 표](../reference/kafka-topics.md)

## 구독 이벤트

| 이벤트 | 받아서 하는 일 | 멱등 처리 |
|---|---|---|
| `market.events.v1` `PurchaseConfirmed` | 판매자 주문이 끝나면(수동 · 자동 확정 모두) 정산 생성. `shippingFee`로 배송비도 정산 때 옮김. `confirmedAt`을 판매자 주문 종료 시각으로 저장 | 정산 UK (`uk_settlement_seller_order_id`) |
| `market.events.v1` `SellerOrderReturned` | 전부 반품이면 판매액, 수수료, 배송비 0이고 정산금 = −`sellerBurdenAmount`인 정산 생성 (부담금 0이면 정산금 0). `returnedAt`을 판매자 주문 종료 시각으로 저장. 형식 오류(필수 값 없음, 부담금 음수)는 재시도 없이 DLT | 정산 UK. 이미 정산이 있으면(구매 확정 정산 포함) 바꾸지 않음 |
| `member.events.v1` | `MEMBER_REPLICA` 저장 · 갱신 | memberId upsert |

## 스케줄러

정산 지급 큐(10초, 끝까지), 정산 대사(매일 09:40), 판매자 주문 대사(매일 09:50), Outbox 재전송 → [스케줄러 표](../reference/schedulers.md)

## 정책

노션 「정책 정리」 5절 기준입니다.

| 주제 | 규칙 |
|---|---|
| 수수료 | 5%, 판매액에만 (배송비 제외), 원 단위 미만 버림 |
| 생성 | 판매자 주문이 끝나면 1번. 반품 진행 중이면 만들지 않음, 모두 수거 전 취소면 만들지 않음, 모두 반품이면 판매액 0, 정산금 = −부담금 (부담금 0이면 정산금 0) |
| 상태 | `PENDING` · `COMPLETED` · `FAILED` (`HOLD` 없음), 실패하면 재시도 |
| 지급 | 건별, `settlementId` 멱등. 0 이상이면 판매자 잔액으로, 음수면 판매자 잔액에서 회수하고 못 받은 금액은 미수금 |
| 돈의 이동 | 정산금 → 판매자 지갑, 수수료 · 배송비 · 판매자 부담금 → `REVENUE` |
| 탈퇴 | 판매자로서 완료되지 않은 정산(`PENDING`, `FAILED`)이 있으면 불가 (0원 정산, 음수 정산 포함: 음수 정산은 회수 전이라 막음). 정산 기록이 없으면 차단 없음. 미수금은 payment가 확인 |
| 대사 | 정산 ↔ payment 정산 원장(판매자 지갑 입금 포함) → [정산 대사](../flows/confirm-settlement.md#정산-대사). 종료된 판매자 주문 ↔ 정산(종류, 판매액, 배송비, 판매자 부담금) → [판매자 주문 대사](../flows/confirm-settlement.md#판매자-주문-대사) |

## 테스트 시나리오

S-G01 · S-G04 · S-G05 · S-H02 → [테스트 시나리오](../testing/scenarios.md)
