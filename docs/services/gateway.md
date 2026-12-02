# Gateway (Spring Cloud Gateway)

> 언제 읽나: Gateway (Spring Cloud Gateway) 코드를 고치거나, 이 서비스가 무엇을 갖고 누구와 통신하는지 확인할 때
> 상태: ✅ 확정 · 마지막 수정 2026-12-02 · 관련: Miro 4 · 6 · 14, A2, 노션 기획안 「MSA 분리 지점」

## 하는 일

| 기능 | 내용 |
|---|---|
| 라우팅 | 외부 경로 `/api/v1/**`를 서비스별로 전달 (market은 K3s Service 이름). `/internal/**`은 라우팅하지 않음 |
| 1차 인증 | RS256 공개키로 서명 · 만료 검증 + 블랙리스트 · 회원 단위 폐기 확인, ADMIN 경로 권한 확인 → [인증 규칙](../conventions/auth.md) |
| 토큰 전달 | 검증한 토큰을 그대로 서비스에 전달 (`X-User-*` 헤더 안 씀) |
| 요청 수 제한 | SCG `RedisRateLimiter`. 로그인 · 인증번호 발송 · 가입 계정 안내 · 중복 확인 · 품종 의미 검색은 IP 기준(`ClientIpKeyResolver`, Nginx가 덮어쓴 `X-Forwarded-For`), 챗봇은 회원 ID 기준(`MemberKeyResolver`, 인증 필터가 남긴 회원 ID). 경로별 값은 아래 「정책」 |
| 타임아웃 · 실패 응답 | 경로별 타임아웃, 서킷 브레이커 없음 → [장애 처리 값](../conventions/resilience.md) |
| CORS | Gateway에서만 처리. 허용 출처는 `CORS_ALLOWED_ORIGINS` (지금 프론트는 같은 출처라 실제로는 안 쓰임) |

K3s에 파드 2개, 롤링 배포. 필터 순서는 접근 로그 → 인증 → 라우팅입니다. WebFlux 버전입니다.

## 소유 테이블

없음 (DB 없음). Redis 키만 읽음 → [Redis 키](../reference/redis-keys.md)

## 외부 API

자체 API 없음. 모든 외부 API를 라우팅 → [외부 API 목록](../reference/external-apis.md)

## 제공하는 내부 API

없음

## 호출하는 내부 API

없음

## 발행 이벤트

없음

## 구독 이벤트

없음

## 스케줄러

없음

## 정책

| 정책 | 내용 |
|---|---|
| 공개 경로 | 상품 · 품종 조회, 로그인 · 로그아웃 · 재발급 · 가입 · 이메일 인증 · 비밀번호 재설정 · 가입 계정 안내, 카카오 로그인(`/oauth2/**` · `/login/oauth2/**` → member, `trusted-proxies`), 택배 웹훅(`X-Api-Key`), 판매자 상점, 판매자 리뷰 목록 · 집계(`GET reviews` · `GET reviews/summary`만, 내 리뷰 · 작성 가능 목록 · 작성 · 삭제는 로그인), 품종 의미 검색(`GET speciesSearches`). 서비스 쪽에도 같은 목록을 설정 |
| 재시도 | 하지 않음 (POST 중복 방지) |
| 요청 수 제한 값 | 로그인 · 인증번호 발송 · 가입 계정 안내 각각 같은 IP의 연속 5회까지 통과하고 바로 이어지는 요청은 429 `TOO_MANY_REQUESTS` (12초마다 1회분이 다시 차므로 "어떤 60초 구간에서도 최대 5회"라는 뜻은 아님). 경로마다 따로 셈. 같은 이메일의 발송 예약 제한은 member가 둠: 60초 1회는 인증 메일 · 가입 계정 안내가 공유, 24시간 5회는 용도별로 따로 셈(재설정 발송 · 안내는 걸려도 같은 200). 품종 의미 검색(`GET speciesSearches`, 부를 때마다 OpenAI 비용)은 같은 IP의 연속 10회까지 통과하고 이어지는 요청은 429 (6초마다 1회분이 다시 참). 🟨 챗봇(`/api/v1/chatbot/**`)은 같은 값을 회원 ID 기준(`MemberKeyResolver`, 인증 필터가 남긴 회원 ID)으로 셈 (외부 AI 비용 보호, #303). 중복 확인(`GET users/nicknameAvailability` · `GET users/phoneAvailability`, 가입된 번호 · 닉네임 대입 방지)은 품종 의미 검색과 같은 값을 경로마다 따로 셈 (#764). 카카오 로그인 시작(`/oauth2/authorization/kakao`)은 제한 없음: 카카오로 보내기만 하고, 브라우저 이동 흐름이라 429면 화면이 깨짐. 전체 경로 기본 제한은 두지 않음 |
| 실패 응답 | 401 · 403 · 429 · 503 · 504 · 502 · 500 · 404 모두 `ApiResponse` → [장애 처리 값](../conventions/resilience.md). 401 code는 서비스와 같게 `UNAUTHORIZED` · `TOKEN_EXPIRED` · `INVALID_TOKEN`(위조 · 폐기 토큰) |

## 테스트 시나리오

S-A01 · S-A02 · S-A03 · S-A04 · S-A05 · S-A08 · S-I03 · S-J01 · S-J02 → [테스트 시나리오](../testing/scenarios.md)
