#!/usr/bin/env bash
# #188 AI 작업 제출 거부 경로(markFailed) 풀 교착 재측정 (186-experiment-log 15-23절).
#   Anew: prof-new(15-19 수정, 거부 시 커밋 직후 단계에서 markFailed REQUIRES_NEW)
#   Afix: prof-fix(요청 생성 트랜잭션이 끝난 뒤 제출·거부 처리)
#   AI 가짜 서버를 60초부터 30초 지연(mode=delay)으로 바꿔 AI 대기열(5 + 50)을 채운다. 무관 API 60세션/s + 프로필 수정 20/s.
#   OKfix: prof-fix, AI 정상(mode=ok) — 회귀 확인. 기록 방식은 batch-fault8.sh와 같다(image.txt, 이번 JVM 로그만).
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f9}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 AI모드 최대라운드
CONDS="Afix planus-loadtest-app:prof-fix delay 6
Anew planus-loadtest-app:prof-new delay 6
OKfix planus-loadtest-app:prof-fix ok 1"
run() {
  local name="$1" img="$2" mode="$3" i="$4" run="$TAG-$1-$4"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done ) & local DUMPER=$!
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=profile FAULT_MODE="$mode" FAULT_DELAY=30 FAULT_RATE=20 RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker inspect planus-loadtest-app-1 --format '{{.Config.Image}} {{.Image}} started={{.State.StartedAt}}' > "loadtest/results/$run/image.txt"
  docker logs --since "$(docker inspect planus-loadtest-app-1 --format '{{.State.StartedAt}}')" planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3 4 5 6}; do
  while read -r -u 3 name img mode maxr; do
    [ "$i" -le "$maxr" ] || continue
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용(ONLY=Anew ROUNDS=3)
    run "$name" "$img" "$mode" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
