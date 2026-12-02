# 용어집 (유비쿼터스 언어)

> 언제 읽나: 같은 대상을 부르는 표준 이름을 찾을 때, 별칭(다른 이름 · 일상어 · 영문)으로 검색할 때, 코드 이름과 문서 이름을 맞출 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-03 · 관련: 노션 「유비쿼터스 언어 정리」, 전체

문서 · 코드 · PR · 회의에서는 「표준 용어」만 씁니다. 「별칭」은 검색용이며 본문에 쓰지 않습니다. 시간 · 금액 · 횟수 같은 값은 여기 적지 않고 「원본」 문서를 봅니다.

## 주문 · 배송

주문 · 배송 · 취소 · 반품 용어입니다 (market 서비스).

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| 주문 | `Orders` | 구매, 주문서 | 구매자가 한 번에 결제한 묶음. 여러 판매자의 상품이 섞일 수 있음 | [market](services/market.md) |
| 판매자 주문 | `SellerOrder` | 판매 주문, 셀러 주문 | 주문을 판매자별로 나눈 단위. 배송 · 배송비 · 정산 · 리뷰 · Kafka Key의 기준 | [market](services/market.md) |
| 주문상품 | `OrdersItem` | 주문 상품, 주문 아이템 | 주문 안의 상품 하나. 취소 · 반품 · 구매 확정의 단위 | [market](services/market.md) |
| 결제 대기 | `PAYMENT_PENDING` (주문) | 미결제 | 잔액이 부족해 결제를 기다리는 주문 | [market 정책](services/market.md#정책) |
| 결제 처리 중 | `PAYMENT_PROCESSING` (주문) | 결제중, 결제 시도 중 | payment에 결제를 요청했고 아직 결과를 반영하지 못한 주문. 결과를 모르면 이 상태로 남고 Saga 복구가 같은 orderId로 다시 요청. 만료하지 않음 | [주문 · 결제](flows/order-payment.md#멈춘-주문-복구) |
| 결제 기한 만료 | `PAYMENT_WINDOW_EXPIRED` | 결제 시간 초과 | 결제 대기 기한이 지나 결제를 거절하는 것. 결제할 때 market이 직접 확인 | [market 정책](services/market.md#정책) |
| 수락 · 거절 | `ACCEPT_PENDING` · `SellerOrderAccepted` · `SellerOrderRejected` | 주문 확인, 주문 승인 | 결제 후 판매자가 주문을 받을지 정하는 단계. 수락해야 배송이 생김 | [market 정책](services/market.md#정책) |
| 수락 마감 | `acceptDeadline` (`SellerOrder.paidAt` 기준) | 수락 기한, 응답 기한 | 판매자가 수락하거나 거절해야 하는 시각. 지나면 자동 거절 | [market 정책](services/market.md#정책) |
| 자동 거절 | – | 자동 취소 (구매자 알림 문구) | 판매자가 기한 안에 응답하지 않아 거절된 주문 | [market 정책](services/market.md#정책) |
| 배송 | `Shipment` | 택배, 배송 건 | 판매자 주문 하나의 택배. 반품은 방향이 다른 새 배송 | [market](services/market.md) |
| 배송 방향 | `direction` (`ShipmentDirection`) | – | 배송이 가는 길인지 반품인지. 판매자 주문 하나에 가는 길 배송은 1개, 반품 배송은 여러 개 | [market](services/market.md) |
| 가는 길 | `OUTBOUND` (배송 방향) | 정방향, 원래 배송 | 판매자 → 구매자로 가는 배송. 구매 확정 · 취소 · 반품 기간은 가는 길 배송으로 판정 | [market](services/market.md) |
| 반품 배송 | `RETURN` (배송 방향) · `Shipment.returnOf` | 반품 택배, 역방향 | 반품 승인 때 주문상품마다 새로 만드는 배송 (구매자 → 판매자). 배송 상태 알림(`ShipmentStatusChanged`)은 발행하지 않고, 수거되면 판매자 알림용 `ReturnPickedUp`만 발행 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 택배 예약 | `BOOKED` | 접수, 택배 접수, 픽업 대기 (화면 표시) | 택배사에 수거를 예약한 상태. 상품 「예약」과 구분해 항상 「택배 예약」으로 씀 | [market 정책](services/market.md#정책) |
| 수거 | `PICKED_UP` | 픽업, 가져감, 집하 | 택배사가 상품을 가져간 상태. 이후에는 취소 대신 반품 | [market 정책](services/market.md#정책) |
| 배송 완료 | `DELIVERED` | 도착 | 구매자에게 도착한 상태. 자동 구매 확정 · 반품 기간의 기준 시점 | [market 정책](services/market.md#정책) |
| 취소 대기 | `CANCEL_PENDING` (배송) | – | 택배사 취소 결과를 기다리는 배송 상태 | [취소 · 환불](flows/cancel-refund.md) |
| 취소 불가 | `CANCEL_LOCKED` (배송) | 수거 임박, 기사 근접 | 기사가 수거지 2km 안에 들어와 구매자가 취소할 수 없는 배송 상태 | [취소 · 환불](flows/cancel-refund.md) |
| 반송 | `RETURNING` · `RETURNED` (택배사) | 취소 반송 | 취소가 인정됐지만 택배사 장애로 이미 수거된 상품을 택배사가 판매자에게 돌려보내는 것 (택배사 비용). 구매자가 신청하는 반품과 다름 | [취소 · 환불](flows/cancel-refund.md) |
| 택배사 | – | 404-express, 모의 택배사, courier | 배송을 맡는 외부 서비스 (지금은 모의 택배사 404-express) | [market](services/market.md) |
| 웹훅 | – | webhook, 콜백 | 택배사가 배송 상태 · 취소 · 요금표 변경을 알려 주는 HTTP 요청 | [market 정책](services/market.md#정책) |
| 배송 조회 | `ShipmentTracking` | 배송 추적, 기사 위치 | 판매자 · 구매자가 한 배송의 단계 · 시각과 택배사의 남은 거리 · 지점을 보는 조회. 남은 거리는 안내용 | [외부 API](reference/external-apis.md#market) |
| 배송비 요금표 | `ShippingFeeTable` (`SHIPPING_FEE_TABLE`) | 운임표 | 지역 구분(기본 + 제주 · 도서산간) 배송비 표. market이 버전과 함께 보관 | [market 정책](services/market.md#정책) |
| 배송 지역 | `ShippingRegion` (`GENERAL` · `JEJU` · `REMOTE`) | 도서산간 여부, 지역 할증 구분 | 배송지 우편번호가 요금표의 어느 할증 구간인지 (일반 · 제주 · 도서산간). 도서산간 → 제주 순으로 보고 할증은 하나만 | [market 정책](services/market.md#정책) |
| 배송비 미리 계산 | `ShippingFeeQuote` | 배송비 견적, 예상 배송비 | 주문서에서 배송지를 고르면 결제 전에 보여 주는 판매자별 배송비. 주문 생성과 같은 계산 | [외부 API](reference/external-apis.md#market) |
| 구매 확정 | `PurchaseConfirmed` · `OrderItemAutoConfirmed` | 구매 완료, 거래 완료 | 구매자가 받았다고 확정 (직접 또는 자동). 정산의 시작점 | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 판매자 주문 종료 판정 | `SellerOrderCompletion` | 정산 판정, 종료 체크 | 판매자 주문의 주문상품이 모두 끝났는지(구매 확정, 취소 완료, 반품 완료) 보고, 끝났으면 정산 이벤트를 한 번 발행하는 판정. 구매 확정, 반품 거절, 취소 완료(환불 확정), 반품 완료 뒤에 부름. 종료 기록은 `seller_order.confirmed_at` | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 취소 | `OrderItemCancelled` · `SellerOrderCancelled` | 주문 취소 | 수거 전에 구매자가 주문상품을 취소하는 것 | [취소 · 환불](flows/cancel-refund.md) |
| 취소 사유 | `cancel_reason` (주문상품) · `CancelReason` (`BUYER`, `SELLER`, `AUTO`) | 취소 원인 | 주문상품이 취소 흐름에 들어간 이유 (구매자 취소, 판매자 거절, 자동 거절). 판매 재개 이벤트의 `reason` | [Kafka 토픽](reference/kafka-topics.md) |
| 취소 중 | `CANCEL_PROCESSING` (주문상품) | 환불 확인 중 | 환불 결과를 모르는 주문상품. 환불이 확정되면 취소 완료 | [취소 · 환불](flows/cancel-refund.md#실패와-재시도) |
| 환불 | `refunds/*` (payment) | 돈 돌려주기, 결제 취소 | **돈**이 주체. 결제한 돈을 구매자에게 돌려주는 것. 원인은 수거 전 취소 · 판매자 거절 · 자동 거절 · 반품 완료 | [payment](services/payment.md#정책) |
| 반품 | `Return*` · `OrderItemReturned` | 환불 요청, 반품 요청, 교환 | **물건(택배)**이 주체. 받은 상품을 판매자에게 택배로 돌려보내는 절차. 끝나면 그 결과로 환불 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 신청 | `ReturnRequest` (`return_request`) · `RETURN_REQUESTED` (주문상품) · `ReturnRequested` | 환불 요청 | 배송 완료 후 판매자 귀책으로 상품을 돌려보내겠다는 요청 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 승인 · 거절 (반품) | `ReturnApproved` · `ReturnRejected` · `RETURN_NOT_DECIDABLE` (이미 처리됨, 409) | 수락 (반품에는 안 씀) | 판매자가 반품을 받아들이거나 거절. 거절하면 그 주문상품은 바로 구매 확정 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 응답 마감 | `returnDeadlineAt` (`ReturnRequest.RESPONSE_PERIOD`) | 반품 응답 기한 | 판매자가 반품 신청을 승인하거나 거절해야 하는 시각. 지나면 자동 승인. 응답 전 반품 신청에만 있음 | [market 정책](services/market.md#정책) |
| 자동 승인 (반품) | `ReturnDecidedBy.AUTO` (`decided_by`) | 반품 자동 수락 | 반품 응답 마감까지 판매자가 응답하지 않아 승인된 반품 신청. 판매자가 직접 승인, 거절하면 `SELLER` | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 사유 | `ReturnReason` (`DAMAGED`, `NOT_AS_DESCRIBED`, `OTHER`) | 반품 원인 | 반품 신청 때 고르는 판매자 귀책 사유 (상품 파손, 설명과 다름, 기타). 기타면 직접 작성 내용 필수 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 배송 중 | `RETURN_IN_TRANSIT` (주문상품) | 반품 수거 중 | 반품이 승인돼 반품 택배가 판매자에게 가는 중인 주문상품 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 환불 중 | `RETURN_PROCESSING` (주문상품) | 반품 도착, 반품 환불 확인 중 | 반품 택배가 판매자에게 도착했고 환불 결과를 기다리는 주문상품 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 도착 처리 | `recoverReturnArrivals` (Saga 복구 단계) | 반품 도착 감지 | Saga 복구가 반품 배송의 배송 완료(`DELIVERED`)를 읽어 반품 배송 중 주문상품을 반품 환불 중으로 바꾸는 단계. 상태만 바꾸고 환불은 부르지 않음 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 환불 | `recoverReturnRefunds` · `OrderReturnRefunder` | 반품 환불 요청 | 반품 환불 중 주문상품을 선점해 트랜잭션 밖에서 상품 금액(전부 반품이면 원래 배송비도)을 환불하는 Saga 복구 단계. 환불이 확정되면 반품 완료 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 반품 완료 | `RETURNED` (주문상품) · `OrderItemReturned` (반품 환불 뒤 발행) | – | 반품 환불이 확정돼 반품이 끝난 것. 택배사 `RETURNED`(반송)와 다름 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |
| 전부 반품 | `SellerOrderReturned` | 전체 반품 | 판매자 주문에서 취소되지 않은 주문상품이 모두 반품 완료된 것 (수거 전 일부 취소와 나머지 반품도 포함). 구매 확정 상품이 없어 판매액, 수수료, 배송비가 0이고 정산금 = −판매자 부담금인 정산을 만듦 (부담금이 0이면 정산금도 0) | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 판매자 부담금 | `sellerBurdenAmount` | 반품비, 왕복 택배비 | 반품 때 판매자가 내는 배송비. 반품 배송비 합이고, 전부 반품이면 원래 배송비도 더함. 전부 반품 = 취소되지 않은 상품이 모두 반품 | [취소 · 환불](flows/cancel-refund.md#반품-환불) |

## 돈

예치금 · 정산 용어입니다 (payment · settlement 서비스).

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| 예치금 | `WALLET` (회원) | 잔고, 잔액, 포인트, 지갑 | 회원 지갑 잔액 | [payment](services/payment.md) |
| 인출 | `CASH_OUT` | 출금, 환급 | 잔액을 계좌로 보내는 것 | [payment 정책](services/payment.md#정책) |
| 인출 잔액 복원 | `CASH_OUT_RESTORE` (`ref_id` = 인출 건 ID) | 인출 취소, 인출 환불 | 은행이 지급 안 됨으로 확정한 인출의 금액을 회원 지갑에 돌려주는 것. 인출 건 1건당 한 번, 미수금이 있으면 먼저 차감 | [payment 정책](services/payment.md#정책) |
| 홀딩 지갑 | `HOLDING` | 보관 계좌, 에스크로 | 결제된 돈을 정산 전까지 맡아 두는 시스템 지갑 | [payment](services/payment.md) |
| 매출 지갑 | `REVENUE` | 수익 계좌, 플랫폼 계좌 | 수수료 · 배송비 · 판매자 부담금이 쌓이는 시스템 지갑 | [payment](services/payment.md) |
| 정산 | `SETTLEMENT` | 정산금 지급 | 판매자 주문이 끝나면 판매액에서 수수료 · 부담금을 빼 판매자에게 줄 돈 | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 음수 정산 | – | 조정 정산, 마이너스 정산 | 정산금(판매액 − 수수료 − 판매자 부담금)이 0보다 작은 정산 | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 미수금 | – | 빚, 미납금 | 음수 정산을 회수하지 못한 금액. 남아 있으면 인출 · 탈퇴 불가 | [구매 확정 → 정산](flows/confirm-settlement.md) |
| 미수금 차감 | `RECEIVABLE_COLLECTION` | 미수금 상환, 미수금 납부, 빚 갚기 | 회원 지갑에 입금(충전, 정산금, 환불)되면 입금액 안에서 미수금을 먼저 빼 `REVENUE`로 옮기는 것. 입금 1건당 한 번 | [payment 정책](services/payment.md#정책) |
| 정산 원장 | `SETTLEMENT`, `SETTLEMENT_FEE`, `SETTLEMENT_COLLECTION`, `SELLER_BURDEN` (`ref_id` = settlementId) | 정산 거래 내역 | payment가 정산 하나를 지급할 때 쓰는 지갑 거래 행 묶음 | [구매 확정 → 정산](flows/confirm-settlement.md#정산-대사) |
| 정산 대사 | `SettlementReconciliation` | 대사, 정합성 검사, reconciliation | settlement의 정산과 payment의 정산 원장을 매일 비교해 어긋난 곳을 기록하는 것. 데이터는 고치지 않음 | [구매 확정 → 정산](flows/confirm-settlement.md#정산-대사) |
| 대사 불일치 | `settlement_reconciliation_mismatch` (`MismatchType`) | 불일치, mismatch | 정산 대사가 찾은 어긋남 한 건. 운영자가 `resolved_at`을 채우기 전까지 미해결로 알림 | [구매 확정 → 정산](flows/confirm-settlement.md#정산-대사) |
| 판매자 주문 대사 | `SellerOrderReconciliation` | Market ↔ Settlement 대사, 정산 누락 점검 | market의 종료된 판매자 주문과 settlement의 정산을 sellerOrderId로 매일 비교해 어긋난 곳을 기록하는 것. 정산을 만들거나 돈을 움직이지 않음 | [구매 확정 → 정산](flows/confirm-settlement.md#판매자-주문-대사) |
| 판매자 주문 대사 불일치 | `seller_order_reconciliation_mismatch` (`SellerOrderMismatchType`) | 정산 누락, 고아 정산 | 판매자 주문 대사가 찾은 어긋남 한 건 (`MISSING_SETTLEMENT`, `SETTLEMENT_MISMATCH`, `ORPHAN_SETTLEMENT`). 운영자가 `resolved_at`을 채우기 전까지 미해결로 알림 | [구매 확정 → 정산](flows/confirm-settlement.md#판매자-주문-대사) |
| 판매자 주문 종료 시각 | `seller_order.confirmed_at`, `settlement.seller_order_closed_at` | 종료 시각, confirmedAt, closedAt | 판매자 주문 종료 판정이 정산 이벤트를 발행한 시각. market은 종료 기록으로, settlement는 정산 이벤트로 받은 같은 값을 저장 | [구매 확정 → 정산](flows/confirm-settlement.md#판매자-주문-대사) |
| 결과 불명 | `InternalApiResultUnknownException` | 타임아웃, 알 수 없음 | 응답이 없어 상대가 처리했는지 모르는 상태. 바로 되돌리지 않고 같은 멱등 키로 확인 | [장애 처리](conventions/resilience.md#결과-불명-처리) |
| 확인 필요 | `REVIEW_REQUIRED` | 수동 처리, 사람 확인 (돈 · 주문) | 자동 복구를 포기하고 사람이 확인해야 하는 상태. 주문(결제 결과 불명), 주문상품(환불 거절, 환불 결과 불명), 배송(택배사가 예약을 거절, 화면에는 `READY`로 보임), 인출(은행 요청 오류, 멱등 키 충돌, 지급 기록 불일치, 복구 한도 도달) | [스케줄러](reference/schedulers.md), [배송 확인 필요 처리](infra/shipment-review-runbook.md), [확인 필요 인출 처리](infra/cash-out-review-runbook.md) |

## 상품 · 검수

상품 상태와 사진 검수 용어입니다 (product 서비스).

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| 판매 중 | `ACTIVE` | 판매중, 활성 | 구매할 수 있는 상품 (숨김이 아닐 때) | [product 정책](services/product.md#정책) |
| 거래 중 | `PAYMENT_PENDING` (상품) | 결제중, 예약됨 | 주문에 예약된 상품. 화면에 「거래 중」으로 표시 | [product 정책](services/product.md#정책) |
| 판매 완료 | `SOLD_OUT` · `market.order-paid.v1` | 판매완료, 품절 | 결제가 끝난 상품 | [product 정책](services/product.md#정책) |
| 숨김 | `hidden` | 비공개 | 상태와 별개로, 판매자 본인만 보게 하는 표시 | [product 정책](services/product.md#정책) |
| 강제 숨김 | `adminHidden` · `PATCH admin/products/{id}/hidden` | 관리자 숨김 | 관리자가 사유와 함께 상품을 구매자에게서 숨기는 것. 판매자 숨김과 따로라 판매자는 풀 수 없음 | [product 정책](services/product.md#정책) |
| 예약 · 예약 해제 | `products/reservations` · `PRODUCT_RESERVATION` · `market.order-expired.v1` · `market.order-failed.v1` | 상품 잡기, 상품 풀기 | 주문할 때 상품을 그 주문에 묶는 것 · 결제 전에 만료 · 결제 확정 실패로 푸는 것 | [내부 API](reference/internal-apis.md) |
| 판매 재개 | `releaseItem` (`hidden`) · `market.order-item-cancelled.v1` · `market.order-item-returned.v1` | 해제, 재판매 | 판매 완료 상품을 다시 판매 중으로 돌리는 것 (거절 · 반품이면 숨김) | [product 정책](services/product.md#정책) |
| 검수 | `REVIEW_PENDING` · `IMAGE_REVIEW` | 심사, 이미지 리뷰 | 등록 · 수정한 상품의 사진 · 글을 자동으로 확인하는 것 | [사진 검수](flows/image-review.md) |
| 반려 | `REJECTED` | 검수 실패, 거절 (상품) | 검수에서 떨어진 상품. 사유 코드가 붙음 | [사진 검수](flows/image-review.md) |
| 관리자 확인 | – | 수동 검수, 사람 확인 (검수) | 자동 판정이 애매해 관리자가 통과 · 반려를 정하는 것 | [사진 검수](flows/image-review.md#관리자-수동-검수) |
| 이의 신청 | – | 재심사 요청 | 자동 반려가 틀렸을 때 수정 없이 관리자 확인을 요청하는 것 | [사진 검수](flows/image-review.md) |
| 2차 확인 | `SecondOpinionJudge` · `SecondOpinionIdentifier` | 두 번째 의견, 보조 식별 | 🟨 Haiku 판정이 품종 불일치일 때 Pl@ntNet으로 한 번 더 식별해 판매자 품종을 지지하면 통과시키는 것 (#704) | [사진 검수](flows/image-review.md) |
| 검수 버전 | `review_version` | – | 수정할 때마다 올라가 오래된 검수 결과를 무시하게 하는 번호 | [사진 검수](flows/image-review.md) |
| 상품 버전 | `version` (`PRODUCT`) · `productVersion` (이벤트) | – | 상품 행을 바꿀 때마다 +1 하는 번호. 받는 쪽이 오래된 상품 이벤트를 버리는 기준 (봉투 `version` · 검수 버전과 다름) | [ADR 0021](decisions/0021-product-event-payload-ai-snapshot.md) |
| 품종 · 별칭 | `SPECIES` · `SPECIES_ALIAS` | 식물 종류, 유통명 | 상품이 속한 식물 종류와 그 다른 이름 | [product](services/product.md) |
| 판매 금지 품종 | `BANNED_SPECIES` | 금지 식물 | 법으로 사고팔 수 없는 품종. 품종 목록과 따로 관리 | [product 정책](services/product.md#정책) |
| 상품 스냅샷 | `product_snapshot` | 상품 사본 (ai) | ai가 상품 이벤트로 채우는 상품 정보 사본 (상품 ID · 품종 ID · 판매자 ID · 상태 · 숨김 · 상품 버전, 챗봇용 제목 · 가격 · 대표 사진 · 설명 · 키우기 메모 · 크기, 모든 상태). 추천 · 챗봇은 판매 중만 고름 | [ADR 0021](decisions/0021-product-event-payload-ai-snapshot.md) |
| 품종 의미 검색 | `SpeciesSearchService` · `speciesSearches` | 문장으로 찾기, 의미 검색, 벡터 검색 | 사용자가 쓴 문장을 임베딩해 품종 벡터에서 가까운 품종과 그 품종의 판매 중 상품을 찾는 것. 상품 의미 검색 · 챗봇과 다름 | [검색 · 추천](flows/search-recommend.md#의미-검색) |
| 상품 문서 | `ProductDocumentFactory` · `product_vector_store` | 상품 임베딩 | 챗봇 의미 검색용으로 상품 하나를 글로 만든 것 (제목 · 품종 특징 · 설명 · 키우기 메모 · 크기). 임베딩해 상품 벡터로 저장 | [ADR 0031](decisions/0031-chatbot-rag-product-document-payload-v3.md) |
| 질문 임베딩 캐시 | `QueryEmbeddingCache` | 임베딩 캐시, 벡터 캐시 | 품종 의미 검색 · 챗봇이 같은 질문을 다시 임베딩하지 않게 질문 벡터를 ai 파드 메모리에 잠시 저장한 것 | [검색 · 추천](flows/search-recommend.md#의미-검색) |
| 추천 평가 세트 | `eval-pairs.csv` | 정답 쌍, 정답 조합 | 누가 봐도 같이 키우기 좋은 품종 짝과 근거. 장바구니 추천 Top-10에 정답 품종이 들어오는 수(적중 수)로 점수 규칙을 비교 | [검색 · 추천](flows/search-recommend.md) |

## 회원 · 인증

회원 · 토큰 용어입니다 (member 서비스 · Gateway).

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| 회원 | `MEMBER` | 사용자, 유저 | 가입한 사람. URL 경로는 `users`, 코드 · 필드는 `member` | [member](services/member.md) |
| 판매자 | `SELLER` | 셀러 | 판매자로 등록한 회원 | [member](services/member.md) |
| 회원 복제본 | `MEMBER_REPLICA` | 레플리카, 회원 사본 | 다른 서비스가 회원 이벤트로 채우는 회원 정보 사본 (계좌는 없음) | [가입과 회원 복제본](flows/signup-and-replica.md) |
| 알 수 없는 회원 | `MemberReplica.UNKNOWN_NICKNAME` | 닉네임 없음, 미확인 회원 | 회원 복제본에 아직 없는 회원(가입 이벤트 반영 전 등)의 닉네임 대신 보여 주는 이름. 「탈퇴한 회원」과 다름 | [외부 API 목록](reference/external-apis.md) |
| 블랙리스트 | `auth:blacklist` | 로그아웃 토큰, 토큰 차단 | 로그아웃한 Access 토큰을 거절하는 목록 | [인증 규칙](conventions/auth.md#토큰-폐기) |
| 회원 단위 폐기 | `auth:revoked-member` | 전체 로그아웃, 모든 기기 로그아웃 | 탈퇴 · 비밀번호 변경 · 재설정 · 소셜 연결 해제로 그 전의 인증을 무효화하는 것. 인증 버전으로 이전 Refresh 재발급을 막고, Redis에 폐기 시각이 기록된 뒤부터 이전 Access도 거절 | [인증 규칙](conventions/auth.md#토큰-폐기) |
| 이중 검증 | – | – | Gateway와 각 서비스가 모두 토큰을 검증하는 것 | [인증 규칙](conventions/auth.md) |
| 탈퇴 | `MemberWithdrawn` | 회원 삭제, 계정 삭제 | 소프트 삭제 · 익명화. 다른 서비스에는 「탈퇴한 회원」으로 표시 | [가입과 회원 복제본](flows/signup-and-replica.md#탈퇴) |
| 탈퇴 기록 | `MemberWithdrawalRecord` (`member_withdrawal_record`) | 재가입 제한 기록 | 탈퇴한 회원의 이메일 · 휴대폰 HMAC과 탈퇴 시각을 재가입 제한 판정용으로 보관하는 기록. 기간이 지나면 삭제 | [가입과 회원 복제본](flows/signup-and-replica.md#재가입-제한) |
| 소셜 연결 해제 | `INACTIVE` (회원 상태) · `SOCIAL_UNLINKED` (폐기 사유) | 카카오 연결 끊김, 연결 해제됨 | 카카오 연결이 끊겼지만 아직 탈퇴하지 않은 회원의 상태. 기존 로그인을 폐기하고 일반 회원 기능을 막음. 재연결 시 복구는 흐름 문서의 정책을 따름 | [가입과 회원 복제본](flows/signup-and-replica.md#카카오-연결-해제-웹훅) |
| 자동 탈퇴 처리 기록 | `handles_withdrawal` | – | 같은 회원 · 같은 연결 해제 상태에 들어온 카카오 연결 해제 웹훅 수신 기록 중 자동 탈퇴(확인 · 탈퇴 · 안내)를 진행하는 하나의 기록. 처리 완료 여부가 아니라 이 절차를 맡도록 선택됐는지를 뜻함 | [가입과 회원 복제본](flows/signup-and-replica.md#연결-해제-상태와-자동-탈퇴-처리-기록) |
| 카카오 연결 해제 웹훅 | `/api/v1/webhooks/kakao/unlink` (수신 기록 `member_kakao_unlink_receipt`) | 연결 해제 알림, unlink callback | 카카오계정 탈퇴 · 강제 탈퇴 · 카카오 관리자 처리 · 사용자 직접 연결 해제로 앱 연결이 끊겼을 때 카카오가 보내는 HTTP 요청. 택배사 「웹훅」과 다름 | [가입과 회원 복제본](flows/signup-and-replica.md#카카오-연결-해제-웹훅) |
| 탈퇴 토큰 | `auth:withdrawal` | – | 카카오 회원이 이메일 재인증 후 받아 최종 탈퇴 요청에 쓰는 일회용 토큰 | [Redis 키](reference/redis-keys.md) |
| Fail-closed | – | 막힘 처리 | 확인 조회가 실패하면 허용하지 않고 막는 정책 (탈퇴) | [가입과 회원 복제본](flows/signup-and-replica.md#탈퇴) |

## MSA

서비스 사이 통신 · 이벤트 용어입니다.

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| 내부 API | `/internal/v1/**` | 내부 REST, 서비스 간 호출 | 서비스끼리 바로 결과가 필요할 때 부르는 API. 외부에서 못 부름 | [서비스 간 REST 규칙](conventions/internal-api.md) |
| HTTP 클라이언트 그룹 | `@HttpExchange` | RestClient, HTTP Interface | 서비스 간 호출을 만드는 방식. 내부 그룹에만 내부 키 · 재시도가 붙음 | [서비스 간 REST 규칙](conventions/internal-api.md#클라이언트) |
| 멱등 키 | `Idempotency-Key` | 중복 방지 키 | 같은 요청이 두 번 와도 한 번만 처리하게 하는 업무 ID. 호출하는 쪽이 넣음 | [서비스 간 REST 규칙](conventions/internal-api.md#멱등-키) |
| 업무 키 | – | 비즈니스 키 | 받는 쪽이 중복 반영을 막는 유일 값 (예: 정산의 판매자 주문 ID) | [이벤트 규칙](conventions/events.md#소비와-멱등) |
| 이벤트 봉투 | `EventEnvelope` | 메시지 형식, 봉투 | 모든 이벤트가 쓰는 공통 형식 (`eventId` · `eventType` · `payload` 등) | [이벤트 규칙](conventions/events.md#메시지-형식) |
| Outbox | `outbox_event` | 아웃박스 | 업무 데이터와 같은 트랜잭션에 저장한 뒤 발행하는 이벤트 표 | [이벤트 규칙](conventions/events.md#outbox) |
| DLT | `원래토픽.DLT` | DLQ, 데드레터 | 재시도해도 실패한 메시지가 가는 토픽 | [이벤트 규칙](conventions/events.md#실패-처리) |
| Saga | – | 사가 | 여러 서비스에 걸친 작업을 단계별로 하고, 실패하면 앞 단계를 되돌리는 방식 | [주문 · 결제](flows/order-payment.md) |

## 인프라

서버 · 도구 이름입니다.

| 표준 용어 | 코드 이름 | 별칭 (검색용) | 뜻 | 원본 |
|---|---|---|---|---|
| Gateway | Spring Cloud Gateway | 게이트웨이, SCG, API 게이트웨이 | 외부 요청을 받아 인증하고 서비스로 보내는 입구 | [gateway](services/gateway.md) |
| Redis | – | 레디스 | 토큰 · 인증번호 · 요청 수 제한을 담는 저장소 | [Redis 키](reference/redis-keys.md) |
| Kafka | – | 카프카 | 서비스 간 이벤트를 전달하는 메시지 브로커 | [Kafka 토픽 표](reference/kafka-topics.md) |
| OpenSearch | – | 오픈서치, ES, 엘라스틱서치 | 상품 검색 엔진 | [검색 · 추천](flows/search-recommend.md) |
| K3s · 파드 | – | 쿠버네티스, k8s | Gateway · market · ai-service를 띄우는 가벼운 쿠버네티스와 그 실행 단위 | [배포](infra/deploy.md) |
| SKIP LOCKED · ShedLock | – | 스케줄러 중복 방지 | 파드가 여럿일 때 스케줄러가 같은 일을 두 번 하지 않게 하는 방법 | [스케줄러](reference/schedulers.md) |
| 분산 추적 | Tempo · `traceparent` | 트레이싱, 트레이스, span, Jaeger, Zipkin | 요청 하나가 Gateway · 서비스 · DB · 외부 API를 거치며 구간마다 걸린 시간을 이어 기록한 것. traceId로 로그와 연결 | [관측](infra/observability.md) |
| 꼬리 샘플링 | `otelcol.processor.tail_sampling` | tail sampling, 테일 샘플링, 추적 샘플링 | 분산 추적이 끝난 뒤 결과(오류 · 걸린 시간)를 보고 Tempo에 남길지 정하는 것. 요청 시작 때 정하는 앱 샘플링과 달리 오류 · 느린 요청을 빠짐없이 남김 | [ADR 0036](decisions/0036-tail-sampling-alloy.md) |
| exporter | node-exporter · postgres-exporter | 익스포터 | 지표를 스스로 내보내지 못하는 서버 · DB 옆에 붙어 Prometheus 형식으로 대신 내보내는 작은 프로그램 | [관측](infra/observability.md) |
| CPU steal | `node_cpu_seconds_total{mode="steal"}` | 스틸, 뺏긴 CPU | t3 크레딧이 바닥나 AWS가 CPU를 묶을 때 오르는 「뺏긴 CPU 시간」. 부하 측정 무효 판단 기준 | [관측](infra/observability.md) |
| AI 요약 | Grafana 주석 태그 `ai-summary` · `/grafana-summary` | AI 노트, 클로드 노트, annotation | Claude Code가 Grafana MCP로 로그 · 지표를 조회해 만든 장애 요약 · 원인 후보. Grafana 주석으로 남겨 대시보드 「AI 요약」 패널에서 봄 | [관측](infra/observability.md) |
| ai-service | – | AI 서버, 추천 서버 | 품종 임베딩 · 추천 · 챗봇을 맡는 서비스 | [ai](services/ai.md) |

## 이름 통일 기준

여러 이름으로 부르던 대상을 아래처럼 정했습니다. 🟨 팀 확인 중이며, 바뀌면 위 표와 함께 고칩니다.

| 대상 | 쓰지 않는 이름 | 표준 용어 | 이유 |
|---|---|---|---|
| 판매자가 주문을 받음 | 승인 | 수락 · 거절 | 반품의 「승인」과 나누기 위해 |
| 판매자가 반품을 받음 | 수락, 환불 승인 | 승인 · 거절 (반품) | 노션 「정책 정리」 7.3 표기 |
| 구매자가 반품을 요청 | 환불 요청 | 반품 신청 | 노션 7절 표기 |
| 돈을 돌려줌 vs 상품을 돌려보냄 | (섞어 씀) | **환불** = 돈 · **반품** = 물건(택배) | 취소해도 환불은 일어남. 반품 이벤트는 `Return*` · `OrderItemReturned` (환불 원인이 취소 · 반품 둘이라 `Refund` 이벤트 이름은 쓰지 않음) |
| 주문 안의 상품 하나 | 주문 상품 | 주문상품 | 노션 표기 |
| `SOLD_OUT` | 판매완료 | 판매 완료 | 노션 상품 상태표 표기 |
| 판매 완료 상품을 다시 팔기 | 해제 | 판매 재개 | 결제 실패 때의 「예약 해제」와 구분 |
| 택배사 예약 | 예약 (단독) | 택배 예약 | 상품 「예약」과 구분 |
| 사진 검수에서 사람이 판단 | 수동 검수, 사람 확인 | 관리자 확인 | 노션 3.3 · 3.4 표기 |
