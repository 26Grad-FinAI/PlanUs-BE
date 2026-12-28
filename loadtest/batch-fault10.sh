#!/usr/bin/env bash
# #188 AI 작업 제출 거부 경로(markFailed) 풀 교착 — 동시 버스트 재측정 (186-experiment-log 15-25절).
#   15-23 조건(AI 가짜 서버 60초부터 30초 지연, 무관 API 60세션/s + 프로필 수정 20/s)에
#   100초에 프로필 수정 40개를 동시에 한 번 더한다(FAULT_BURST=40). 풀(10)보다 많은 요청이 동시에 거부 경로에 들어가게 한다.
#   Bfix: prof-fix, Bnew: prof-new. 라운드마다 Bfix → Bnew. 기록 방식은 batch-fault9.sh와 같다(image.txt, 이번 JVM 로그만).
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f10}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지
CONDS="Bfix planus-loadtest-app:prof-fix
Bnew planus-loadtest-app:prof-new"
run() {
  local name="$1" img="$2" i="$3" run="$TAG-$1-$3"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done ) & local DUMPER=$!
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=profile FAULT_MODE=delay FAULT_DELAY=30 FAULT_RATE=20 \
    FAULT_BURST=40 FAULT_BURST_AT_S=100 RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker inspect planus-loadtest-app-1 --format '{{.Config.Image}} {{.Image}} started={{.State.StartedAt}}' > "loadtest/results/$run/image.txt"
  docker logs --since "$(docker inspect planus-loadtest-app-1 --format '{{.State.StartedAt}}')" planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3 4 5}; do
  while read -r -u 3 name img; do
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용(ONLY=Bnew ROUNDS=3)
    run "$name" "$img" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
