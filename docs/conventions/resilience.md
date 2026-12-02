# 타임아웃 · 재시도 · 서킷 브레이커

> 언제 읽나: 외부 호출이나 서비스 간 호출의 실패 처리를 정할 때

> 상태: ✅ 확정 · 마지막 수정 2026-12-02 · 관련: Miro 14, 노션 기획안 「장애 처리」

## 공통값

| 항목 | 값 |
|---|---|
| 라이브러리 | Resilience4j는 쓰지 않음 → [ADR 0011](../decisions/0011-no-circuit-breaker.md). 타임아웃은 HTTP 클라이언트 설정, 재시도는 `common-web` 그룹 설정기 |
| 내부 호출 `internal` | 연결 1초 · 응답 3초 |
| 재시도 | 연결 실패만 0.2초 쉬고 1번 (요청이 도착하지 않아 다시 보내도 안전). 503 · 응답 타임아웃 · 4xx는 재시도 안 함 |
| Gateway 기본 | 연결 1초 · 응답 10초, 재시도 없음 (POST 중복 방지). 연결 풀은 서비스 주소마다 · 파드마다 100개, 자리 대기 1초 (#661) |
| Gateway 실패 응답 | 연결 불가 · 연결 풀 자리 대기 1초 초과 503(요청이 서비스에 안 감, 다시 시도 안전) · 응답 타임아웃 504(결과 불명, 프론트가 상태 조회) · 응답 중 끊김 502 · 그 밖의 에러 500 + 로그 · 경로 없음 404. 모두 `ApiResponse` (`GatewayExceptionHandler`) |
| 업무 재시도 | 호출 한 번 안의 재시도가 끝난 뒤 「나중에 다시 하기」는 스케줄러가 맡음 → [스케줄러](../reference/schedulers.md) |

## 호출별 값

| 대상 | 연결 / 응답 | 재시도 | 실패하면 |
|---|---|---|---|
| Gateway → 각 서비스 | 1초 / 10초, 연결 풀 100 · 자리 대기 1초 | 없음 | 죽은 파드는 K3s가 분배에서 뺌, 모두 죽으면 연결 거절 → 503. 서비스가 느려 풀이 차면 1초 뒤 503 (붙잡힌 요청이 쌓여 Gateway가 OOMKilled되지 않게, #661) |
| Gateway → 충전 승인 | 1초 / 65초 | 없음 | – |
| Gateway → 회원 탈퇴 (`POST users/me/withdrawal`) | 1초 / 20초 | 없음 | 504는 탈퇴 결과 불명 → 자동 재요청 안 함 (#407) |
| Gateway → SSE | 타임아웃 끔 | 없음 | – |
| Gateway → 택배 웹훅 | – / 5초 | 없음 | – |
| Gateway → ai 챗봇 (`/api/v1/chatbot/**`) | 1초 / 20초 | 없음 | 504 (질문 · 답변 저장 여부 불명, 프론트는 같은 질문을 다시 보내도 됨). 응답 제한은 응답 헤더가 올 때까지만 잼(SCG `NettyRoutingFilter`): 🟨 스트리밍(`messages/stream`)은 검색이 끝나면 헤더를 보내므로 그 뒤 답변 시간은 아래 ai 스트림 제한이 정함 |
| Gateway → Redis (토큰 폐기 확인) | 명령 1초 | 없음 | Fail-closed: 503 (확인 못 한 토큰은 통과시키지 않음) |
| Gateway → Redis (요청 수 제한) | 명령 1초 | 없음 | SCG 기본대로 통과 (제한 없이 진행) |
| 내부 REST (기본) | 1초 / 3초 | 연결 실패만 1회 | 조회는 fallback, 돈 · 상태는 결과 불명 처리 |
| settlement → payment 정산 지급 | 1초 / 3초 | 연결 실패만 1회 | 4xx, 5xx, 응답 타임아웃, 연결 실패 모두 정산을 `FAILED`로 두고(`last_error`에 원인 구분), 정산 지급 큐가 같은 `settlementId` 멱등 키로 포기 없이 다시 보냄. 응답 타임아웃(결과 불명)도 되돌리지 않고 같은 키로 다시 보내 결과를 맞춤. 간격 → [스케줄러 표](../reference/schedulers.md) |
| settlement → payment 정산 원장 조회 (정산 대사) | 1초 / 3초 | 연결 실패만 1회 | 조회라 fallback 없이 그 배치(100개)만 건너뛰고 불일치를 기록하지 않음. 일부 배치면 `PARTIAL`, 모두면 `FAILED`. 다음 날 회차가 다시 봄 |
| settlement → market 정산 대상 조회 (판매자 주문 대사) | 1초 / 3초 | 연결 실패만 1회 | 조회라 fallback 없이 이번 회차를 `FAILED`로 끝내고 불일치를 기록하지 않음. 다음 날 회차가 겹치는 기간을 다시 봄 |
| market → product 예약 | 1초 / 3초 (product 처리 상한 2초) | 연결 실패만 1회 | 주문 실패. 응답 타임아웃이면 다시 호출하지 않고 주문 실패 + `market.order-failed.v1`로 해제 |
| market → payment 결제 | 1초 / 3초 | 연결 실패만 1회 | 4xx와 첫 호출의 연결 실패는 확정 실패라 예약 해제 후 실패. 응답 타임아웃, 5xx, Saga 복구 중 연결 실패는 결과 불명 → `PAYMENT_PROCESSING` 유지, Saga 복구가 같은 orderId로 다시 호출 → [ADR 0023](../decisions/0023-order-payment-transaction-saga.md) |
| market → payment 환불 | 1초 / 3초 | 연결 실패만 1회 | 타임아웃이면 결과 불명 → 주문상품 「취소 중」, Saga 복구가 같은 키로 다시 요청, 5번 안 되면 `REVIEW_REQUIRED` |
| member → market · payment · settlement (탈퇴 확인) | 1초 / 3초, **병렬** | 연결 실패만 1회 | Fail-closed: 탈퇴 막음. 최악 약 5.2초(연결 1 + 쉼 0.2 + 재연결 1 + 응답 3). 그 뒤 카카오 연결 해제(최악 4초)까지 이어져 탈퇴 POST는 Gateway 전용 라우트 20초 |
| member → 카카오 연결 해제 (탈퇴) | 1초 / 3초 | 없음 | 탈퇴 막음(503 `SOCIAL_UNLINK_FAILED`). 탈퇴 토큰은 이미 소모돼 재인증 후 다시 시도. 이미 해제된 회원의 `-101`은 성공으로 처리 (DB의 `provider_id`로 부른 연결 해제 응답에만) |
| market → ai 추천 | 1초 / 2초 | 연결 실패만 1회 (common-web 공통, 최악 약 4.2초) | 빈 목록 (장바구니 조회는 영향 없음, 화면은 최신 상품으로 대신 → [ADR 0029](../decisions/0029-cart-recommendation-latest-fallback-on-screen.md)) |
| product → OpenSearch | 1초 / 2초, 연결 풀 · 동시 검색 상한 20, 자리 대기 0.2초 | 연결 실패만 1회 | DB LIKE 검색으로 대신 (관련도 · 오타 허용 · 한국어 분석 없음). 응답 없이 멈춰도 최대 약 2초, 상한이 차면 0.2초 뒤 대신 (#574) |
| product → OpenAI Moderation · Claude Haiku (사진 검수) | 🟨 3초 / 20초 | 비동기 최대 3회 (4xx는 408 · 429만 재처리) | 자동 통과 · 자동 반려 없이 관리자 확인 |
| ✅ product → Pl@ntNet (품종 불일치 2차 확인, #704) | 3초 / 15초 (`custom.review.plantnet.*`) | 없음 (429 하루 한도 포함) | 관리자 확인 그대로, 엔진 오류 재처리 안 함. 404(식물 아님)는 후보 없음 |
| ai → OpenAI 임베딩 (품종 의미 검색 · 🟨 챗봇 질문) | 3초(연결 포함 전체, `custom.species-search.timeout`) | 없음 (Spring AI 기본 3회를 끔) | 품종 의미 검색 503 `SEMANTIC_SEARCH_UNAVAILABLE`, 챗봇 503 `CHATBOT_UNAVAILABLE`. 검색용 모델(`QueryEmbedder`)을 따로 만들어 추천 · 재임베딩과 설정을 나눔 |
| 🟨 ai → OpenAI 임베딩 (상품 문서, 상품 이벤트) | Spring AI 기본 (따로 설정 안 함) | Spring AI 기본 3회 | 1 · 2 · 4초 Kafka 재시도 후 DLT. 스냅샷은 저장됨, `target=PRODUCT` 재임베딩으로 맞춤 |
| ai → OpenAI 임베딩 (재임베딩 운영 API) | ⬜ 미정 (따로 설정 안 함) | ⬜ 미정 | ⬜ 미정 |
| 🟨 ai 챗봇 품종 검색 (DB, 상품 검색과 동시에) | 2초(검색 시작부터, `custom.chatbot.species-search-timeout`, #636) | 없음 | 품종 검색 실패와 같은 응답(예외 그대로). 상품 검색이 실패하면 품종 검색을 기다리지 않고 상품 검색 오류로 바로 응답. 넘긴 쿼리는 DB에서 끝까지 돔 |
| 🟨 ai → Claude Haiku (챗봇 답변) | 10초 | 없음 | 200 고정 문장 + 상품 카드 (`answerGenerated=false`). 최악 임베딩 3초 + 품종 검색 2초 + Haiku 10초로 Gateway 20초 안 |
| 🟨 ai → Claude Haiku (챗봇 스트리밍 답변, #635) | 15초 (`custom.chatbot.anthropic.stream-timeout`) | 없음 | `done` 이벤트로 고정 문장 + 상품 카드. SSE 응답 전체는 30초(`custom.chatbot.stream.timeout`)에 끝내고, 그 뒤 조각을 못 보내면 생성을 멈추고 저장하지 않음 |
| payment → 토스페이먼츠 | 3초 / 60초 | 없음 | 결과 불명 → `PENDING` 유지, 결제 조회로 `APPROVED`, `FAILED`, `REVIEW_REQUIRED` 중 하나로 확정 → [스케줄러 표](../reference/schedulers.md) |
| market → 모의 택배사 | 3초 / 5초 | 10초 큐 + 건별 백오프 10초 → 30초 → 1분 고정, **포기 없음** | 배송 `READY` · `CANCEL_PENDING` 유지. 서킷 없음 |
| market → 모의 택배사 (배송 조회) | 1초 / 2초 | 없음 | 남은 거리 · 지점 · 세부 단계만 null, 응답은 200 (DB 트랜잭션 밖에서 호출). 서킷 없음 |
| payment → 모의 은행 | 3초 / 5초 | 없음 (신청 요청 안에서는 한 번, 다시 보내기는 복구 스케줄러만) | 200 `COMPLETED` → `COMPLETED`. 422 확정 실패 → `FAILED` + 잔액 복원. 400 `INVALID_IDEMPOTENCY_KEY`, `BAD_REQUEST_DATA`, 409 `IDEMPOTENCY_KEY_REUSED`, 200이나 422인데 `idempotencyKey`, `amount`가 요청과 다름 → `REVIEW_REQUIRED`(잔액 복원 안 함). 401 `UNAUTHORIZED` → `PENDING` 유지, 복구 횟수에 넣지 않고 5분 뒤 다시 조회(ERROR 로그, 지표). 5xx, 타임아웃, 연결 실패, 200이나 422인데 필수값 누락이나 알 수 없는 failureCode, 그 밖의 응답 → 결과 불명, `PENDING` 유지(잔액은 차감된 채로). 복구 스케줄러가 같은 키(인출 건 ID)로 조회: 200 확정이면 반영, 200인데 누락이나 불일치면 `REVIEW_REQUIRED`, 404면 신청 시점 스냅샷으로 다시 지급(은행은 같은 키, 같은 본문이면 한 번만 처리), 결과 불명이면 1분, 5분, 15분, 30분 간격으로 다시, 5번째 확보에서도 확정하지 못하면 `REVIEW_REQUIRED` → [스케줄러 표](../reference/schedulers.md). 서킷 없음 |
| member → Gmail SMTP | 연결 · 응답 · 쓰기 각 5초 | 없음 (사용자가 재발송) | 메일 전용 실행기에서 비동기 발송(응답은 SMTP를 기다리지 않음). SMTP 실패는 메일 스레드가 그 요청의 예약을 정리하고, 정리가 끝나면 다시 요청 가능. 메일 작업 제출 거절 시에만 가입 · 계좌 변경 `EMAIL_SEND_FAILED` → [메일 발송](../reference/external-apis.md#메일-발송) |

## 서킷 브레이커

**쓰지 않습니다** (Gateway 포함) → [ADR 0011](../decisions/0011-no-circuit-breaker.md)

- 서킷이 열리면 그 기능이 통째로 멈추고, 대비책이 또 필요하며, 실패를 일부러 일으켜 열 수도 있습니다.
- 대신 죽은 파드는 K3s readiness가 요청 분배에서 빼고, 모두 죽으면 연결이 바로 거절되어 Gateway가 503을 돌려줍니다.
- 오래 기다리는 문제는 타임아웃으로, 돈 · 상태는 결과 불명 처리로 막습니다.

## 결과 불명 처리

응답 타임아웃이 났다고 **바로 보상(되돌리기)하지 않습니다.** 상대가 처리했을 수도 있기 때문입니다.

1. 업무 상태는 도메인별 "진행 중" 상태 하나로 둡니다 (`PAYMENT_PROCESSING`, `CANCEL_PENDING` 등).
2. 원인은 `last_error` 칸에 남깁니다 (`TIMEOUT`, `CONNECTION_REFUSED` 등).
3. 스케줄러가 같은 멱등 키로 다시 요청하거나 결과를 조회합니다.
4. 실제로 실패한 것이 확인될 때만 보상합니다.

흐름 → [주문 · 결제](../flows/order-payment.md), [취소 · 환불](../flows/cancel-refund.md)
