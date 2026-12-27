#!/usr/bin/env bash
# #188 /health 타임아웃 분리 재측정 (186-experiment-log 15-15절).
#   Bold: fix2(수정 전) /health 120초 지연 2/s   Bnew: fix3(수정 후) 같은 조건   OKnew: fix3 정상 응답 2/s (회귀 확인)
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f5}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 모드 도착률 지연 최대라운드
CONDS="Bold planus-loadtest-app:fix2 delay 2 120 3
Bnew planus-loadtest-app:fix3 delay 2 120 3
OKnew planus-loadtest-app:fix3 ok 2 120 1"
run() {
  local name="$1" img="$2" mode="$3" rate="$4" delay="$5" i="$6" run="$TAG-$1-$6"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=aihealth FAULT_MODE="$mode" FAULT_DELAY="$delay" FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { echo "중단: $run"; exit 1; }
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  while read -r -u 3 name img mode rate delay maxr; do
    [ "$i" -le "$maxr" ] || continue
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용
    run "$name" "$img" "$mode" "$rate" "$delay" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
