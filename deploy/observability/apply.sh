#!/usr/bin/env bash
# 데이터 서버 관측 설정 반영 (#744). docs/infra/deploy.md 「CI/CD」 표의 「관측 설정 반영」 행
#
# 사용 (데이터 서버 ~/replant 에서, pull 한 뒤):
#   bash deploy/observability/apply.sh <pull 전 커밋>
# Actions 「Observability Deploy」가 데이터 서버 러너에서 이렇게 부른다. 사람이 손으로 불러도 같다.
#
# <pull 전 커밋>과 지금 HEAD 사이에 바뀐 관측 파일만 보고, 그 파일을 쓰는 컨테이너만 다시 띄운다.
#   docker-compose.observability.yml → compose up -d (바뀐 서비스만 새로 만듦, 새 서비스 추가)
#   prometheus.yml → 문법 검사(promtool) 뒤 prometheus 재시작
#   loki.yml · tempo.yml · blackbox.yml → 해당 컨테이너 재시작
#   grafana/** (알림 규칙 · 대시보드 · 데이터 소스) → grafana 재시작 (파일로만 등록하는 설정이라 재시작해야 읽음)
#   alloy/ 는 앱 서버 것이라 여기서 다루지 않는다 (같은 워크플로의 앱 서버 job)
# 데이터 서비스(docker-compose.data.yml: PostgreSQL · Kafka · OpenSearch)는 건드리지 않는다.
set -euo pipefail
cd "$(dirname "$0")/../.."

OLD=${1:?pull 전 커밋}
COMPOSE_FILE=docker-compose.observability.yml

# compose 파일의 ${DATA_IP}: 이 서버의 사설 IP (deploy/data/up.sh와 같은 방법)
if [ -z "${DATA_IP:-}" ]; then
  token=$(curl -fsS -X PUT http://169.254.169.254/latest/api/token -H "X-aws-ec2-metadata-token-ttl-seconds: 60")
  DATA_IP=$(curl -fsS -H "X-aws-ec2-metadata-token: $token" http://169.254.169.254/latest/meta-data/local-ipv4)
fi
export DATA_IP
compose() { docker compose -f "$COMPOSE_FILE" "$@"; }

changed=$(git diff --name-only "$OLD" HEAD -- "$COMPOSE_FILE" deploy/observability | grep -v '^deploy/observability/alloy/' || true)
if [ -z "$changed" ]; then
  echo "바뀐 데이터 서버 관측 파일 없음 ($OLD → $(git rev-parse --short HEAD))"
  exit 0
fi
echo "바뀐 파일:"; echo "$changed" | sed 's/^/  /'

restart=""
add() { case " $restart " in *" $1 "*) ;; *) restart="$restart $1" ;; esac; }
while read -r f; do
  case "$f" in
    "$COMPOSE_FILE") ;;
    deploy/observability/prometheus.yml) add prometheus ;;
    deploy/observability/loki.yml) add loki ;;
    deploy/observability/tempo.yml) add tempo ;;
    deploy/observability/blackbox.yml) add blackbox-exporter ;;
    deploy/observability/grafana/*) add grafana ;;
    deploy/observability/apply.sh) ;;
    *) echo "::warning::어느 컨테이너가 쓰는지 모르는 파일: $f (손으로 확인)" ;;
  esac
done <<< "$changed"

# 1) prometheus.yml은 재시작 전에 검사한다. 틀렸으면 아무것도 바꾸지 않고 멈춘다 (지금 떠 있는 Prometheus는 옛 설정 그대로)
if echo "$changed" | grep -qx deploy/observability/prometheus.yml; then
  docker run --rm --entrypoint promtool -v "$PWD/deploy/observability:/c:ro" \
    "$(docker inspect -f '{{.Config.Image}}' replant-prometheus)" check config /c/prometheus.yml
fi

# 2) compose 파일이 바뀌었으면 compose가 바뀐 서비스만 새로 만든다 (새 서비스도 여기서 뜸)
if echo "$changed" | grep -qx "$COMPOSE_FILE"; then
  compose up -d
fi

# 3) 설정 파일만 바뀐 컨테이너 재시작 (파일은 읽기 전용으로 마운트돼 있어 재시작해야 읽음)
for s in $restart; do
  echo "재시작: $s"
  compose restart "$s"
done

# 4) 상태 확인. 실패하면 Actions가 빨갛게 보이고, 이전 설정으로 되돌리려면 git checkout <이전 커밋> -- <파일> 뒤 이 스크립트를 다시 부른다
wait_ok() { # wait_ok <이름> <명령>
  for _ in $(seq 1 30); do
    if eval "$2" >/dev/null 2>&1; then echo "정상: $1"; return 0; fi
    sleep 2
  done
  echo "::error::$1 가 60초 안에 정상이 되지 않음"
  docker logs --tail 40 "replant-$1" 2>&1 | grep -i -E 'error|fail' | tail -10 || true
  return 1
}
ok=true
wait_ok prometheus "curl -fsS http://$DATA_IP:9090/-/ready" || ok=false
wait_ok grafana "curl -fsS http://127.0.0.1:3000/api/health" || ok=false
case " $restart " in *" blackbox-exporter "*) wait_ok blackbox-exporter "docker exec replant-prometheus wget -qO- http://blackbox-exporter:9115/-/healthy" || ok=false ;; esac
compose ps --format '{{.Name}} {{.Status}}'
[ "$ok" = true ]
