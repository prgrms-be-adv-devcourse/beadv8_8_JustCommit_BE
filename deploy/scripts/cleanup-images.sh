#!/usr/bin/env bash
# 앱 서버 옛 이미지 정리 (#674). docs/infra/deploy.md 「CI/CD」 표의 「옛 이미지 정리」 행
#
# 사용 (앱 서버에서):
#   bash deploy/scripts/cleanup-images.sh            # dry-run: 지울 목록만 출력 (기본)
#   bash deploy/scripts/cleanup-images.sh --apply    # 실제로 지움. CD가 배포에 성공한 뒤 이걸 부른다
#
# 대상: replant 서비스 이미지(ghcr.io/prgrms-be-adv-devcourse/replant-*)만. 서비스마다
#   남김 = 컨테이너 · 파드가 쓰는 이미지(멈춘 것 포함) + 배포 태그 파일(~/replant/.env)의 태그 + 그다음으로 새 태그 1개(되돌리기용)
#   지움 = 그 밖의 태그 (latest 포함, 서버는 latest를 쓰지 않음)
# 건드리지 않음: 볼륨(어떤 경우에도), replant-* 밖의 이미지(404-express · 503-bank · alloy · redis · K3s 시스템 이미지)
# 지우기는 태그 하나씩. 컨테이너가 쓰는 이미지는 docker rmi · crictl rmi가 거절하므로 -f를 쓰지 않는다
set -uo pipefail

APPLY=false
[ "${1:-}" = "--apply" ] && APPLY=true
PREFIX=ghcr.io/prgrms-be-adv-devcourse/replant
TAGS_FILE="$HOME/replant/.env"
COMPOSE_SERVICES="member product payment settlement notification"
K3S_SERVICES="gateway market ai"
CRICTL="sudo -n k3s crictl"

removed=0; failed=0
say() { echo "$*"; }
del() { # del <도구> <이미지 참조>
  if [ "$APPLY" = true ]; then
    if out=$($1 rmi "$2" 2>&1); then say "  지움 $2"; removed=$((removed + 1))
    else say "  ⚠ 못 지움 $2 — $(echo "$out" | tail -n 1)"; failed=$((failed + 1)); fi
  else
    say "  지울 것 $2"; removed=$((removed + 1))
  fi
}

say "== $( [ "$APPLY" = true ] && echo 적용 || echo 'dry-run (지우지 않음, --apply로 실제 실행)' ) · $(date '+%F %T')"
say "디스크 $(df -h / | awk 'NR==2{print $5 " (" $3 " / " $2 ")"}')"

# ---------- compose (docker) ----------
used_ids=$(docker ps -aq | xargs -r docker inspect -f '{{.Image}}' | sort -u)
for s in $COMPOSE_SERVICES; do
  repo="$PREFIX-$s"
  var="$(echo "$s" | tr '[:lower:]' '[:upper:]')_TAG"
  pinned=$(sed -n "s/^$var=//p" "$TAGS_FILE" 2>/dev/null | tail -n 1)
  # 태그마다 「생성 시각 태그 이미지ID」, 새 것부터
  rows=$(docker images "$repo" --format '{{.Tag}}' | grep -v '^<none>$' \
    | while read -r t; do echo "$(docker image inspect -f '{{.Created}} {{.Id}}' "$repo:$t") $t"; done | sort -r)
  [ -z "$rows" ] && continue
  say "[$s] 배포 태그 ${pinned:-(없음)}"
  prev_kept=false
  while read -r created id tag; do
    if echo "$used_ids" | grep -qx "$id" || [ "$tag" = "$pinned" ]; then
      say "  남김 $tag (사용 중)"
    elif [ "$tag" != latest ] && [ "$prev_kept" = false ]; then
      say "  남김 $tag (되돌리기용 직전)"; prev_kept=true
    else
      del docker "$repo:$tag"
    fi
  done <<< "$rows"
done

# ---------- K3s (containerd) ----------
if $CRICTL version >/dev/null 2>&1; then
  k3s_used=$($CRICTL ps -a -o json | python3 -c 'import json,sys; print("\n".join(sorted({c["imageRef"] for c in json.load(sys.stdin)["containers"]})))')
  for s in $K3S_SERVICES; do
    repo="$PREFIX-$s"
    rows=$($CRICTL images -o json | python3 -c '
import json, sys
repo = sys.argv[1]
for img in json.load(sys.stdin)["images"]:
    for t in img.get("repoTags") or []:
        if t.rsplit(":", 1)[0] == repo:
            print(img["id"], t.rsplit(":", 1)[1])' "$repo" \
      | while read -r id tag; do
          created=$($CRICTL inspecti -o json "$id" | python3 -c 'import json,sys; print(json.load(sys.stdin)["info"]["imageSpec"].get("created",""))')
          echo "$created $id $tag"
        done | sort -r)
    [ -z "$rows" ] && continue
    say "[$s] K3s"
    prev_kept=false
    while read -r created id tag; do
      if echo "$k3s_used" | grep -qx "$id"; then
        say "  남김 $tag (사용 중)"
      elif [ "$tag" != latest ] && [ "$prev_kept" = false ]; then
        say "  남김 $tag (되돌리기용 직전)"; prev_kept=true
      else
        del "$CRICTL" "$repo:$tag"
      fi
    done <<< "$rows"
  done
else
  say "[K3s] crictl을 쓸 수 없어 건너뜀 (sudo 권한 확인)"
fi

# 태그가 하나도 없는 이미지(<none>)는 어디서도 쓰지 않는 것만 docker가 지운다. 볼륨 · 빌드 캐시는 건드리지 않음
if [ "$APPLY" = true ]; then
  docker image prune -f >/dev/null
  say "디스크 $(df -h / | awk 'NR==2{print $5 " (" $3 " / " $2 ")"}') · 지운 태그 $removed개 · 실패 $failed개"
else
  say "지울 태그 $removed개 (dry-run)"
fi
# 못 지운 것이 있어도 배포를 실패로 만들지 않는다 (경고만)
exit 0
