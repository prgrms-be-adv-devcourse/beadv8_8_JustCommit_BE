# 확인 필요 인출 처리

> 언제 읽나: 「인출 확인 필요」나 「은행 인증 실패」 알림을 받았거나, 은행 지급 결과를 자동으로 확정하지 못한 인출을 처리할 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-02 · 관련: [payment 정책](../services/payment.md#정책), [스케줄러](../reference/schedulers.md), [장애 처리](../conventions/resilience.md), [관측](observability.md), #390

## 언제 생기나

인출 신청 직후 지급이나 인출 지급 복구가 아래 응답을 받으면 인출 건을 `PENDING` → `REVIEW_REQUIRED`로 바꾸고 더 보내지 않습니다. 잔액은 복원하지 않고 차감된 채로 두며, 회원은 이 인출이 끝나기 전까지 탈퇴할 수 없습니다.

| `last_error` | 언제 | 이 응답으로 알 수 있는 것 |
|---|---|---|
| `POST 400 INVALID_IDEMPOTENCY_KEY`, `POST 400 BAD_REQUEST_DATA` | 은행이 지급 요청 형식을 거절 | 이 요청은 처리되지 않음. 이전 요청의 결과는 모름 |
| `POST 409 IDEMPOTENCY_KEY_REUSED` | 같은 키(인출 건 ID)에 다른 본문의 지급 기록이 은행에 있음 | 이 요청은 처리되지 않음. 그 키의 은행 기록은 이 인출 건과 다른 지급 |
| `POST 200 ... 불일치`, `POST 422 ... 불일치` | 은행 지급 기록의 `idempotencyKey`나 `amount`가 요청과 다름 | 모름 |
| `GET 200 ...` | 조회한 지급 기록에 필수값이 없거나, 요청과 다르거나, 모르는 failureCode | 모름 |
| `..., 자동 복구 한도 도달(확보 5회)` | 5번째 확보의 마지막 조회도 결과 불명이거나 404 (첫 확보는 신청 30초 뒤, 이후 1분, 5분, 15분, 30분 간격. 실제 시각은 스케줄러 실행 주기(1분)와 은행 호출 시간만큼 늦어질 수 있음) | 앞부분이 마지막 조회 결과. `GET 404 TRANSFER_NOT_FOUND`면 조회 시점까지 은행이 이 키로 처리한 적 없음 |

은행 401은 확인 필요로 바꾸지 않습니다 → [은행 인증 실패 (401)](#은행-인증-실패-401)

인출 신청 응답과 인출 내역에는 `REVIEW_REQUIRED`가 그대로 보입니다.

## 알림

| 신호 | 내용 |
|---|---|
| 지표 | `payment_cash_outs_review_required` (확인 필요 인출 수), `payment_cash_outs_pending_oldest_requested_timestamp_seconds` (가장 오래된 `PENDING` 인출의 신청 시각, epoch 초. 없으면 0), `payment_bank_unauthorized_total` (은행 401 횟수). 건수와 신청 시각은 인출 지급 복구 스케줄러가 실행마다 갱신하고, 나이는 알림 쿼리가 `time()`으로 계산 |
| 알림 규칙 | 「인출 확인 필요」, 「인출 결과 불명 지연」, 「은행 인증 실패」 → [알림 규칙](observability.md#알림-규칙) |
| 로그 | payment ERROR 「인출 확인 필요(REVIEW_REQUIRED)」, 「은행 인증 실패(401)」, key-value `cashOutId`, `사유`. 은행 응답은 WARN 「은행 POST 확인 필요 응답」, 「은행 GET 결과 불명」, 「은행 GET 인증 실패」 |

## 확인 순서

| 순서 | 할 일 | 보는 곳 |
|---|---|---|
| 1 | ERROR 로그에서 `cashOutId`와 사유를 찾음 | Loki |
| 2 | 인출 건의 `status`, `amount`, `attempt_count`, `next_attempt_at`, `last_error`, `requested_at`을 읽음 | payment DB `cash_out` (읽기만) |
| 3 | 원장에 차감(`CASH_OUT`)과 복원(`CASH_OUT_RESTORE`)이 있는지: `ref_id = cashOutId` | payment DB `wallet_transaction` (읽기만) |
| 4 | 은행 기록: `GET /api/v1/transfers/{cashOutId}` (`X-Api-Key`) | 모의 은행 |

## 처리

### 은행 인증 실패 (401)

401은 `REVIEW_REQUIRED`로 바꾸지 않고 인출 건을 `PENDING`으로 둡니다. 복구 횟수에 넣지 않고 5분(`auth-error-delay`)마다 다시 조회하므로, 키를 고치면 SQL 없이 복구 스케줄러가 이어 갑니다.

| 구분 | 내용 |
|---|---|
| 확실한 것 | 401을 받은 그 요청은 은행이 처리하지 않음 (은행은 인증부터 봄) |
| 확실하지 않은 것 | 그 인출 건의 이전 요청(신청 직후 지급, 앞선 재지급)이 처리됐는지. 그래서 키를 고친 뒤에도 조회(GET)부터 하고, 기록이 없을 때(404)만 같은 키와 신청 시점 스냅샷으로 다시 지급 |
| 남는 값 | `status = PENDING`, `last_error = POST 401 UNAUTHORIZED` 또는 `GET 401 UNAUTHORIZED`, `attempt_count`는 그대로, `next_attempt_at` = 401을 받은 시각 + 5분 |

| 순서 | 할 일 |
|---|---|
| 1 | payment `BANK_API_KEY`와 모의 은행 `~/503-bank/.env`의 `BANK_API_KEY`를 같은 값으로 맞추고 고친 쪽을 다시 띄움 → [환경변수](../reference/env-vars.md) |
| 2 | 은행 조회(확인 순서 4)가 401이 아닌지 확인 |
| 3 | 다음 복구 예정 시각(`next_attempt_at`)이 지나면 스케줄러가 집어 조회부터 이어 감. 「은행 인증 실패」 알림이 멈추고 `PENDING` 인출이 줄어드는지 확인 |

키를 고치지 않으면 인출은 `PENDING`으로 계속 남습니다. 「인출 결과 불명 지연」 알림이 함께 울립니다.

### 그 밖의 사유

운영자는 잔액, 원장(`wallet_transaction`), 미수금을 SQL로 직접 고치지 않습니다. 인출 건을 `REVIEW_REQUIRED` → `PENDING`으로 되돌리기만 하고(재개 SQL), 확정, 잔액 복원, 재지급은 인출 지급 복구 스케줄러가 은행 조회 결과대로 앱 코드로 합니다. 잠금 순서(회원 지갑 → 인출 건 → `REVENUE`), `PENDING`일 때만 하는 전이, 인출 건 1건당 복원 1행이 그대로 지켜집니다.

기존 오류가 `IDEMPOTENCY_KEY_REUSED`(409)인 경우에는 은행 조회 결과의 멱등 키와 금액이 일치하더라도 동일 인출 건으로 단정하지 않습니다. 은행 응답에는 계좌 정보가 없어 수취 계좌가 다른 지급일 수 있기 때문입니다. 충돌 원인이 해결되기 전까지 복구를 재개하지 않습니다.

| 은행 조회 결과 (확인 순서 4) | 처리 방안 | 실행 |
|---|---|---|
| 이 인출 건의 지급 성공 확인: 동일 인출 건임이 검증된 `COMPLETED` (`idempotencyKey` = 인출 건 ID, `amount` = 인출 금액) | `COMPLETED`로 확정 | 재개 SQL. 스케줄러가 조회로 확인해 `COMPLETED` |
| 이 인출 건의 지급 실패 확인: 동일 인출 건임이 검증된 `FAILED` (알려진 failureCode) | `FAILED`로 확정, 잔액 복원 | 재개 SQL. 스케줄러가 조회로 확인해 `FAILED` + 잔액 복원(미수금이 있으면 먼저 차감) |
| 404 (지급 기록 없음) | 원인을 해결한 뒤 자동 복구 재개 | 은행 장애가 끝난 것을 확인한 뒤 재개 SQL. 조회 404 → 같은 키, 신청 시점 스냅샷으로 재지급 |
| 금액이나 멱등 키 불일치 | 원인 조사, 상태 유지 | 재개하지 않음 (재개해도 같은 불일치로 다시 `REVIEW_REQUIRED`). 은행 기록이 바로잡힌 뒤에만 재개 SQL |
| 409 멱등 키 충돌 | 은행의 기존 지급 기록과 우리 요청 정보(신청 시점 스냅샷) 조사, 상태 유지 | 재개하지 않음 (같은 키에 다른 본문의 기록이 있어 재지급해도 다시 409) |
| 은행 응답 오류가 이어짐 (5xx, 타임아웃) | 은행 장애를 해결한 뒤 다시 확인 | 은행 조회가 정상인 것을 확인한 뒤 재개 SQL |

재개 SQL입니다.

```sql
-- 확인 필요 인출을 인출 지급 복구로 되돌린다. 잔액과 원장은 건드리지 않는다
-- attempt_count = 0: 복구 횟수를 다시 5회 쓴다 (남은 횟수가 없으면 첫 조회가 마지막 조회가 되어 404여도 재지급하지 않음)
-- next_attempt_at = 지금: 지금이나 그 전 시각이면 스케줄러 다음 실행(1분 안)에 집힌다
update cash_out
   set status = 'PENDING',
       attempt_count = 0,
       next_attempt_at = localtimestamp,
       updated_at = localtimestamp
 where id = :cashOutId
   and status = 'REVIEW_REQUIRED';
```

| 순서 | 할 일 |
|---|---|
| 1 | 위 표에서 재개하는 경우인지 확인 |
| 2 | 재개 SQL 실행. 1행이 아니면 이미 처리된 건이므로 멈춤 |
| 3 | 스케줄러 다음 실행 뒤 인출 건의 `status`, `last_error`와 원장(확인 순서 3)을 다시 확인 |
| 4 | 같은 사유로 다시 `REVIEW_REQUIRED`가 되면 원인이 남아 있음. 확인 순서부터 다시 |
