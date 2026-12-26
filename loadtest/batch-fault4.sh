#!/usr/bin/env bash
# #188 후속 3 수정 재측정 (186-experiment-log 15-13절). 신규 가입 저장을 로그인 트랜잭션 밖으로 옮긴 이미지(fix2)를 잰다.
#   X1: fix(수정 전, 사용자 200)  Y1: fix2(수정 후, 사용자 200)  Z: fix2 + Kakao 30초 지연 5/s (앞선 수정이 유지되는지)
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f4}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 사용자수 모드 도착률 지연 최대라운드
CONDS="X1 planus-loadtest-app:fix 200 ok 40 8 2
Y1 planus-loadtest-app:fix2 200 ok 40 8 3
Z planus-loadtest-app:fix2 200 delay 5 30 2"
run() {
  local name="$1" img="$2" users="$3" mode="$4" rate="$5" delay="$6" i="$7" run="$TAG-$1-$7"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done ) & local DUMPER=$!
  STUB_USERS="$users" APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=kakao FAULT_MODE="$mode" FAULT_DELAY="$delay" FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker logs planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  while read -r -u 3 name img users mode rate delay maxr; do
    [ "$i" -le "$maxr" ] || continue
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용(ONLY=X1 ROUNDS=1)
    run "$name" "$img" "$users" "$mode" "$rate" "$delay" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
