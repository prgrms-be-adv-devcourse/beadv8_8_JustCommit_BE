# member 서비스

> 언제 읽나: member 서비스 코드를 고치거나, 이 서비스가 무엇을 갖고 누구와 통신하는지 확인할 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-01 · 관련: Miro 5 · 6, A1, 노션 기획안 「MSA 분리 지점」

## 하는 일

| 기능 | 내용 |
|---|---|
| 가입 · 로그인 | 이메일 인증 가입, 카카오 · 네이버(카카오 구조 재사용) 로그인, 가입 계정 안내(아이디 찾기), 비밀번호 재설정 |
| 토큰 | RS256 개인키로 Access 30분 · Refresh 1일 발급, 재발급마다 Refresh 교체, 로그아웃 · 회원 단위 폐기 → [인증 규칙](../conventions/auth.md) |
| 회원 정보 | 닉네임 · 비밀번호 · 계좌(이메일 재인증) 변경, 배송지(최대 4개), 판매자 등록 · 소개글 |
| 계좌 | AES-256-GCM 암호화, HMAC으로 중복 막음, payment에 내부 API로 제공 (복제 안 함) |
| 탈퇴 | 본인 재확인(로컬 비밀번호 · 카카오 이메일 재인증) · 3곳 병렬 확인 · 카카오 연결 해제 · 익명화 · 30일 재가입 불가, 카카오 연결 해제 웹훅 처리 → [가입 · 탈퇴 흐름](../flows/signup-and-replica.md#탈퇴) |
| 회원 정보 전파 | 회원 정보 · 판매자 배송지 목록 변경을 이벤트로 발행 |

## 소유 테이블

| 테이블 | 설명 |
|---|---|
| `MEMBER` | 회원 (계좌 암호문 · HMAC · 인증 버전 포함) |
| `ADDRESS` | 배송지 (최대 4개, 기본 1개) |
| `SELLER` | 판매자 등록 정보 · 소개글 · 상품 검수 동의 버전 · 시각 |
| `MEMBER_WITHDRAWAL_RECORD` | 탈퇴 기록: 이메일 · 휴대폰 HMAC + 탈퇴 시각 (30일 보관, `member_id` 없음) |
| `MEMBER_KAKAO_UNLINK_RECEIPT` | 카카오 연결 해제 웹훅 수신 기록. 받은 값(`provider_id`는 NULL 허용 · `referrer_type` · `received_at`, 입력 길이 제한) · 단계(`status`: `PENDING` · `INACTIVATED` · `NOTICE_PENDING` · `DONE` · `IGNORED` · `INVALIDATED` · `DUPLICATE` · `FAILED`) · 재개 단계(`resume_state`) · 연결 해제 상태(`member_id` · `unlink_version`) · 자동 탈퇴 처리 기록 표시(`handles_withdrawal`, NOT NULL 기본 false) · 처리권(`attempt_no` · `lease_until`) · 재시도(`failure_count` · `next_attempt_at`) · `last_error`(정해진 오류 코드만). 제약: 부분 UNIQUE `(member_id, unlink_version) WHERE handles_withdrawal`, CHECK `NOT handles_withdrawal OR (member_id IS NOT NULL AND unlink_version IS NOT NULL)`, 재로그인 무효화용 `(provider_id, status)` 인덱스 Flyway V10 → [처리 흐름](../flows/signup-and-replica.md#카카오-연결-해제-웹훅) |
| `OUTBOX_EVENT` | 발행 대기 이벤트 (`common-messaging-outbox`, Flyway V2) |
| `MEMBER_TOKEN_REVOCATION` | 탈퇴 · 비밀번호 변경 · 재설정 토큰 폐기 작업 (끊은 시각 · 보관 기한 · Redis 기록 상태, Flyway V4, 재설정 사유 V5, 소셜 연결 해제 사유 V9) |

## 외부 API

`auth/email/send` · `auth/email/verify` · `auth/login` · `auth/logout` · `auth/reissue` · `users` · `users/social` · `users/nicknameAvailability` · `users/phoneAvailability` · `users/me` · `users/me/nickname` · `users/me/password` · `users/me/account/verifications` · `users/me/account/changeTokens` · `users/me/account` · `users/me/addresses` · `users/me/addresses/{id}/default` · `sellers/consent-policy` · `sellers` · `sellers/{sellerId}` · `sellers/me/intro` + 카카오 로그인 2개 · `users/me/withdrawal`(GET · POST) · `users/me/withdrawal/verifications` · `users/me/withdrawal/tokens` · `webhooks/kakao/unlink`(GET · POST, 카카오 웹훅) → [외부 API 목록](../reference/external-apis.md)

## 제공하는 내부 API

| API | 부르는 서비스 | 상태 |
|---|---|---|
| `GET /internal/v1/members/{memberId}/account` 계좌 조회 | payment (인출 신청 때) | ✅ member 구현 · ✅ payment 연동(#387) |

상세 → [내부 API 목록](../reference/internal-apis.md)

## 호출하는 내부 API

| 대상 | 용도 | 상태 |
|---|---|---|
| market · payment · settlement | 탈퇴 확인 (병렬, Fail-closed): `GET /internal/v1/{orders, payments, settlements}/members/{memberId}/withdrawalCheck`, 공통 응답 `hasWithdrawalBlocker` · `blockingReasons` · `details`, 결과 `ALLOWED` · `BLOCKED` · `UNAVAILABLE` (탈퇴는 `ALLOWED`일 때만) | ✅ member 클라이언트 · 결과 취합 구현 · ✅ 실제 서비스 연동 (market #278 · payment #329 · settlement #441, 확인: [탈퇴 측정 기록](../../perf/withdrawal/README.md) #531) |

카카오 외부 API (내부 서비스가 아님): 연결 해제(어드민 키 + 회원번호, 실패하면 탈퇴 막음, 이미 해제된 회원의 `-101`은 성공 처리, #407) · 연결 상태 조회(웹훅 비동기 처리, 200이면 연결됨 · 400 + `-101`이면 끊김 · 그 밖은 재시도, #422) → [탈퇴 흐름](../flows/signup-and-replica.md#탈퇴)

## 발행 이벤트

Outbox(`common-messaging-outbox`)로 발행합니다. Key는 `memberId`입니다.

| 토픽 | 이벤트 | 발행 시점 | 상태 |
|---|---|---|---|
| `member.events.v1` | `MemberCreated` | 로컬 · 소셜 가입 | ✅ |
| `member.events.v1` | `MemberUpdated` | 판매자 등록 · 닉네임 변경 (바뀐 경우만) | ✅ |
| `member.events.v1` | `MemberWithdrawn` | 탈퇴 (직접 탈퇴 · 웹훅 자동 탈퇴) | ✅ 직접 탈퇴 · 웹훅 자동 탈퇴(#422) |
| `member.address.events.v1` | `MemberAddressChanged` (판매자 배송지 목록, 암호화) | 판매자 등록 · 배송지 추가 · 기본 배송지 변경 · 수정 · 삭제 (판매자만, 바뀐 뒤 전체 목록. 수정은 실제로 바뀐 경우만) | ✅ |

payload (받는 쪽은 upsert, `occurredAt`이 저장된 값보다 오래되면 무시):

| 이벤트 | payload |
|---|---|
| `MemberCreated` · `MemberUpdated` | `{ "memberId": 7, "nickname": "초록손", "role": "MEMBER", "seller": false }` (바뀐 칸만이 아니라 바뀐 뒤 전체 값) |
| `MemberWithdrawn` | `{ "memberId": 7 }` |
| `MemberAddressChanged` | `{ "memberId": 7, "encryptedAddresses": "v1.k1:..." }` (암호화 전 주소 형식 → [Kafka 토픽 표](../reference/kafka-topics.md)) |

- `role`: `MEMBER` · `SELLER` · `ADMIN`
- `seller`: 판매자 등록 여부. ADMIN도 판매자가 될 수 있어 `role`과 따로 보냄 (ADMIN 변경은 지금 SQL이라 이벤트 없음)

상세 → [Kafka 토픽 표](../reference/kafka-topics.md)

## 구독 이벤트

없음

## 스케줄러

| 작업 | 주기 | 하는 일 |
|---|---|---|
| 토큰 폐기 재처리 | 10초 | Redis 기록을 확인하지 못한 폐기 작업을 보관 기한까지 다시 기록 → [스케줄러](../reference/schedulers.md) |
| 탈퇴 기록 정리 | 1시간 | 30일 지난 탈퇴 기록 삭제 → [스케줄러](../reference/schedulers.md) |
| 카카오 연결 해제 웹훅 처리 | 10초 | 수신 기록을 단계별로 처리, 단계별 최초 포함 5회 시도 후 `FAILED` → [스케줄러](../reference/schedulers.md). 멈춘 기록의 재개 · 종료 → [운영 절차](../infra/kakao-unlink-runbook.md) |

## 정책

노션 「정책 정리」 2절 기준입니다.

| 주제 | 규칙 |
|---|---|
| 가입 정보 | 이메일 · 비밀번호 · 닉네임 · 휴대폰 · 환급 계좌 · 배송지 필수 (소셜도 같음, 임시 가입 토큰 10분) |
| 입력 규칙 | 비밀번호 8~20자 영문 · 숫자 각 1개 이상(BCrypt) · 닉네임 2~8자 · 휴대폰 01로 시작 11자리 |
| 이메일 인증 | 6자리 5분, 5번 틀리면 폐기(다시 받으려면 재발송), 가입 인증 완료 30분(재설정은 30분 · 계좌 변경 · 탈퇴는 10분짜리 일회용 토큰을 대신 발급). 목적(가입 · 비밀번호 재설정 · 계좌 변경 · 탈퇴)별로 따로 저장해 다른 목적의 인증을 쓰지 못함(계좌 변경 · 탈퇴 목적은 로그인 필수 전용 API에서만 처리하고 공개 이메일 인증 API에서는 400). 발송 예약은 60초에 한 번(이메일 단위, 가입 계정 안내와 공유) · 첫 예약부터 24시간 5회(가입 인증 · 비밀번호 재설정 · 가입 계정 안내 · 계좌 변경 · 탈퇴별로 따로 셈, 한 용도의 요청이 다른 용도의 한도를 소진하지 않음). 용도별로 나눠 한 이메일의 전체 발송 가능량은 늘었고, 실제 발송량은 계정 상태와 지원 기능에 따라 다름. 한계: 제3자가 재설정 요청 자체를 반복하면 해당 이메일의 재설정 한도를 소진할 수 있음(Gateway IP 제한으로 완화하지만 여러 IP를 이용한 요청까지 완전히 막지는 못함). 가입 발송은 제한을 429로 알리고, 재설정 발송 · 가입 계정 안내는 같은 200 → 요청 · 응답 [외부 API](../reference/external-apis.md#비밀번호-재설정--가입-계정-안내), 키 [Redis 키](../reference/redis-keys.md). 메일은 요청 밖에서 비동기로 보냄 → [메일 발송](../reference/external-apis.md#메일-발송) |
| 가입 계정 안내 (아이디 찾기) | 이메일을 받아, 활동 중인 회원 중 현재 지원하는 로그인 방식(이메일 · 카카오)으로 가입한 계정에 로그인 방식을 메일로 안내(이메일 로그인은 비밀번호 재설정 안내 포함). 응답으로 가입 여부를 알 수 없게 유효한 요청은 같은 200 → [외부 API](../reference/external-apis.md#비밀번호-재설정--가입-계정-안내) |
| 중복 | 이메일 · 닉네임 · 휴대폰 · 계좌(HMAC)는 회원마다 달라야 함. 계좌는 HMAC(`account:{은행}:{계좌번호}`, `MEMBER_HMAC_KEY`)으로 가입 · 소셜 가입 · 계좌 변경에서 사전 조회 + DB UNIQUE, 409 `DUPLICATE_ACCOUNT` |
| 소셜 | 이메일 동의 필수, 같은 이메일의 로컬 회원이 있으면 가입 막음 |
| 로그인 실패 | 무엇이 틀렸는지 구분하지 않고 `LOGIN_FAILED` |
| 권한 | 가입하면 `MEMBER`, 판매자 등록하면 바로 `SELLER` (상품 검수를 위한 외부 AI 이용 · 국외 이전 동의 필수, 버전 · 시각 기록) |
| 판매자 등록 동의 | 상품 사진 · 글은 검수에만 쓰므로 학습 이용 동의는 받지 않음(자체 학습 없음, 외부 AI API의 학습 공유 설정 꺼짐). 등록 요청의 `reviewConsentAgreed`(true) · `reviewConsentVersion` 필수: 누락 · 미동의 400, 현재 버전과 다르면 409 `REVIEW_CONSENT_VERSION_MISMATCH`(회원 잠금 전에 확인). 현재 문구 · 버전은 `SellerReviewConsentPolicy` 상수를 `GET sellers/consent-policy`로 제공(로그인 필요, 프론트는 문구를 따로 쓰지 않음)하고, DB에는 버전과 서버 시각만 저장. 문구를 바꾸면 버전을 올리고 이전 문구 전문은 같은 PR에서 `docs/policies/seller-review-consent/{version}.md`로 보존. 그 버전으로 실제 동의를 받은 뒤에는 문구를 고치지 않고 새 버전 발행 → [ADR 0025](../decisions/0025-seller-review-consent-versioning.md) |
| 여러 기기 | 동시 로그인 허용 |
| 회원 행 잠금 | 로그인 · 소셜 로그인 · 재발급 · 토큰 폐기 · 비밀번호 변경 · 비밀번호 재설정(둘 다 토큰 폐기를 거침) · 배송지 추가 · 기본 변경 · 수정 · 삭제 · 판매자 등록 · 소개글 수정 · 닉네임 변경 · 계좌 변경 · 탈퇴(비밀번호 확인 · 최종 처리) · 카카오 재로그인 복구 · 웹훅 처리(#422)가 같은 회원 행 잠금(`MemberLocker`)을 씀 (잠금 조회에만 대기 3초, 넘으면 `MEMBER_BUSY`: API 요청은 409, 카카오 로그인은 프론트 `/oauth/callback?error=MEMBER_BUSY`로 리다이렉트. 저장 · 이벤트 없이 롤백. 잠금을 잡은 뒤 저장 쿼리에는 기존 `lock_timeout`이 적용됨). 로컬 로그인 · 기존 회원의 소셜 로그인 · 재발급은 발급 초가 최근 폐기 초보다 클 때만 Access를 발급함. 조건을 충족하지 못하면 잠금을 풀고 기다린 뒤 다시 실행하며(한 번에 최대 1초, 2회 시도), 그래도 충족하지 못하면 같은 `MEMBER_BUSY`. 잠금 대기 3초 × 2와 발급 시각 대기 1초를 더한 7초는 두 대기의 상한 합이고 전체 응답 시간은 아님 → [인증 규칙](../conventions/auth.md#토큰-폐기) |
| 비밀번호 변경 | 현재 비밀번호 확인 후 변경하고 모든 기기 로그아웃(토큰 폐기 → [인증 규칙](../conventions/auth.md#토큰-폐기)). 현재 비밀번호가 틀리면 400 `INVALID_CURRENT_PASSWORD`, 새 비밀번호가 같으면 400 `SAME_AS_CURRENT_PASSWORD`, 소셜 회원은 400 `PASSWORD_NOT_SET`. 변경이 커밋되면 200(이 기기 Refresh 쿠키 만료, `revocationCompleted`로 폐기 기록 완료 여부를 따로 전달, `false`면 다른 기기 로그아웃이 늦어질 수 있음), 커밋 결과 불명은 503 `RESULT_UNKNOWN`(자동 재시도 금지, 새 비밀번호로 로그인해 확인). 같은 인증 버전에서 현재 비밀번호를 5회 틀리면(탈퇴의 비밀번호 오답도 합산하고, 막히면 탈퇴도 막음) 이후 변경 요청을 막음(5번째 오답도 400, 이후는 첫 오답부터 24시간이 되는 시점까지 429 `PASSWORD_CHANGE_LOCKED` + `Retry-After`, 재설정으로 안내). 변경 · 재설정이 커밋되면 실패 횟수 초기화 |
| 비밀번호 재설정 | 재설정 목적 이메일 인증 → 일회용 재설정 토큰(30분, 인증번호를 보낼 때의 인증 버전에 묶여 그 뒤 비밀번호가 바뀌면 쓸 수 없음) → 새 비밀번호 저장 · 모든 기기 로그아웃. 대상은 활동 중인 로컬 회원, 소셜 · 탈퇴 회원에게는 메일을 보내지 않음(응답은 같음) → [외부 API](../reference/external-apis.md#비밀번호-재설정--가입-계정-안내) |
| 계좌 변경 | 이메일 재인증 → 일회용 계좌 변경 토큰(10분, 발송 당시 인증 버전에 묶임) → 변경(소셜도 같음). 정산 대기 · 진행 중 인출이 있어도 가능하고 다른 서비스 확인 호출 · `MemberUpdated` 발행은 없음 (정산금은 지갑으로, 인출은 신청할 때의 계좌로 지급). 처리 순서: 토큰 확인(지우지 않음) → 회원 행 잠금 · 인증 버전 확인 → 다른 회원과 같은 계좌인지 사전 조회 → 토큰 꺼내기(GETDEL) → 저장. 요청 형식 오류 · 잠금 대기 초과 · 중복 사전 조회 실패는 토큰이 남고, 토큰 오류(없음 · 만료 · 이미 사용 · 다른 회원 · 인증 버전 변경)는 400이며 그 토큰은 다시 쓸 수 없음. 변경 성공 · 같은 계좌 · 꺼낸 뒤의 UNIQUE 위반 · 저장 실패는 토큰이 소모됨. 같은 계좌 · 예금주면 저장하지 않음(변경 시각 그대로), 예금주만 다르면 수정. 한계: 외부 계좌 인증이 없어 계좌 실존 · 예금주 일치 · 소유 여부를 확인하지 않으므로 잘못된 계좌 등록을 막지 못함 / 소유 확인 없는 중복 차단이라 다른 사람이 먼저 등록한 계좌를 실제 소유자가 등록하지 못할 수 있음 / HMAC이 비어 있는 기존 회원은 데이터 초기화 전까지 중복 차단이 보장되지 않음 / 잠금 대기 제한(3초)은 회원 행 잠금 조회에만 걸려, 그 뒤 계좌 UNIQUE 확인 대기에는 적용되지 않음 → 요청 · 응답 [외부 API](../reference/external-apis.md#계좌-변경) |
| 계좌 표시 | 화면은 뒤 4자리만, 로그에 원문 금지, 복호화는 member 안에서만. payment에는 member가 복호화해 응답 (⬜ 운영 전송 보호 방식(서비스 간 HTTPS 또는 응답 암호화)은 payment · 인프라 담당과 정함) |
| 배송지 | 회원당 최대 4개 · 기본 1개(회원 행 잠금). 수정은 보낸 항목만 바꾸는 부분 수정(상세 주소 · 배송지 이름은 빈 문자열로 지움, 우편번호 · 주소는 함께, 우편번호나 기본 주소가 바뀌면 상세 주소도 함께 보냄(비우려면 `""`, 없으면 400 `ADDRESS_DETAIL_REQUIRED`), 기본 여부는 기본 변경 API로만). 기본 배송지는 삭제할 수 없음(409 `DEFAULT_ADDRESS_NOT_DELETABLE`, 다른 배송지를 기본으로 바꾼 뒤 삭제). 남의 배송지는 404. 배송지를 바꾸는 모든 경로(추가 · 기본 변경 · 수정 · 삭제 · 판매자 등록)가 회원 행을 먼저 잠근다 |
| 판매자 상점 | 판매자 정보(닉네임 · 소개글 · 등록일)는 누구나 봄(공개 경로는 Gateway · member 양쪽에 등록). 판매자가 아니거나 없는 회원 · 탈퇴한 판매자는 404 `SELLER_NOT_FOUND` (URL 직접 접근 포함. 화면은 판매자 정보를 주는 응답의 `sellerWithdrawn`으로 상점 링크를 숨김). 소개글 500자는 판매자 본인만 수정(판매자 행이 없으면 403 `NOT_SELLER`), 빈 문자열은 삭제 |
| 회원 상태 | `ACTIVE` · `INACTIVE`(카카오 연결 해제 후 아직 탈퇴하지 않은 상태) · `DELETED`(탈퇴). `INACTIVE`는 기존 Refresh 재발급과 일반 회원 기능을 제한하며, 기존 Access는 회원 단위 폐기 규칙에 따라 차단함(폐기 기록이 `PENDING`인 동안은 통과할 수 있음). 정상 카카오 로그인은 복구 경로로 사용(`UNLINK_FROM_ADMIN`으로 `INACTIVE`가 된 회원 포함). 정산 · 환급용 내부 계좌 조회는 유지 → [인증 규칙](../conventions/auth.md#토큰-폐기) · [탈퇴 흐름](../flows/signup-and-replica.md#카카오-연결-해제-웹훅) |
| 탈퇴 재확인 | 로컬은 현재 비밀번호(비밀번호 변경과 실패 횟수 공유), 카카오는 이메일 재인증 → 일회용 탈퇴 토큰(10분, 발송 당시 인증 버전에 묶임). 최종 탈퇴 요청에서 탈퇴 가능 여부 확인보다 먼저 함 → [탈퇴 흐름](../flows/signup-and-replica.md#직접-탈퇴) |
| 탈퇴 | → [가입 · 탈퇴 흐름](../flows/signup-and-replica.md#탈퇴) |

⬜ 미정: 요청 수 제한 허용 횟수 → [미정 항목](../open-questions.md)

## 테스트 시나리오

S-A01 · S-A04 · S-A08 ~ S-A11 · S-B01 ~ S-B11 → [테스트 시나리오](../testing/scenarios.md)
