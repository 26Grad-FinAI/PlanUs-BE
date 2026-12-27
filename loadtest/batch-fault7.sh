#!/usr/bin/env bash
# #188 프로필 저장 뒤 예산 산출 트리거 풀 교착 재측정 (186-experiment-log 15-19절).
#   Pold: prof-old(수정 전, 커밋 직후 단계에서 REQUIRES_NEW 트리거)  Pnew: prof-new(수정 후, 트랜잭션이 끝난 뒤 트리거)
#   외부 장애 없음(mode=ok). 무관 API 60세션/s + 프로필 수정 FAULT_RATE/s (60초부터 4분). 덤프는 부하 시작 후 90~210초에 5회.
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f7}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 프로필수정/s 최대라운드
CONDS="Pold20 planus-loadtest-app:prof-old 20 3
Pnew20 planus-loadtest-app:prof-new 20 3
Pold5 planus-loadtest-app:prof-old 5 2
Pnew5 planus-loadtest-app:prof-new 5 1"
run() {
  local name="$1" img="$2" rate="$3" i="$4" run="$TAG-$1-$4"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done ) & local DUMPER=$!
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=profile FAULT_MODE=ok FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker logs planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  while read -r -u 3 name img rate maxr; do
    [ "$i" -le "$maxr" ] || continue
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용(ONLY=Pold20 ROUNDS=1)
    run "$name" "$img" "$rate" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
