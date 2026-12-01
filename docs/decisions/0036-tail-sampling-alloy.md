# 0036. 추적은 Alloy 꼬리 샘플링으로 줄인다

> 상태: ✅ 확정 · 결정일 2026-12-01 · 결정한 사람: 인프라 담당
> 대체: 0027 · 대체됨: -

## 배경

[ADR 0027](0027-tempo-distributed-tracing.md)은 트래픽이 적다고 보고 모든 요청을 추적해 Tempo에 저장했습니다. 그런데 MSA 부하 측정(#628)에서 Tempo가 데이터 서버 CPU를 67~72% 썼고, 그 수치가 데이터 서버 CPU · p95 비교에 섞였습니다(#662). 저장량을 줄이면서도 장애를 볼 때 필요한 추적(오류 · 느린 요청)은 남겨야 합니다.

## 결정

0027의 구성(서비스 → OTLP → Alloy → Tempo, 보관 3일)은 그대로 두고, 앱 서버 Alloy에 꼬리 샘플링(`otelcol.processor.tail_sampling`)을 넣습니다. 서비스는 계속 100% 보냅니다. Alloy는 첫 span을 받은 뒤 10초 기다렸다가 아래 중 하나라도 맞으면 Tempo로 보냅니다.

| 정책 | 조건 |
|---|---|
| 오류 | span 상태 `ERROR` |
| 5xx | span 태그 `outcome=SERVER_ERROR` |
| 느린 요청 | 추적 전체 500ms 초과 |
| 나머지 | 10% |

## 고른 이유

장애를 볼 때 로그에서 누르는 traceId는 대부분 오류 · 느린 요청이라, 꼬리 샘플링이면 그 추적은 항상 Tempo에 있습니다. 설정은 Alloy 한 파일만 바뀌고 서비스 코드 · 배포는 그대로입니다.

## 다른 안

| 안 | 버린 이유 |
|---|---|
| 0027 그대로 (100% 저장) | 부하 때 Tempo가 데이터 서버 CPU를 크게 씀 |
| 서비스에서 10%만 (`management.tracing.sampling.probability: 0.1`) | 요청 시작 때 정해서 오류 · 느린 요청도 90%가 사라짐. 로그 → 추적 이동이 대부분 빈 화면 |
| Tempo 쪽에서 거르기 | Tempo가 다 받은 뒤 버리는 것이라 데이터 서버 부하가 줄지 않음 |

## 영향

- 정상 요청은 로그에 traceId가 있어도 Tempo에 추적이 없을 수 있습니다(90%).
- 판단을 기다리는 10초 동안 Alloy가 추적을 메모리에 들고 있습니다. 상한 5천 건, Alloy 메모리 한도 256m(`docker-compose.app.yml`).
- [관측](../infra/observability.md), `deploy/observability/alloy/config.alloy`, `common-logging` 주석. 구현은 #662.
