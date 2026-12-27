#!/usr/bin/env bash
# #188 프로필 저장 트리거 풀 교착 재현 빈도 (186-experiment-log 15-21절).
#   15-19와 같은 조건(무관 API 60세션/s + 프로필 수정 20/s, 60초부터 4분, 덤프 90~210초 5회)을
#   Pnew20 → Pold20 순서로 번갈아 ROUNDS번 반복한다. 15-19와 다른 점은 기록뿐이다:
#   실행마다 앱 이미지 ID(image.txt)를 남기고, 앱 로그는 이번 JVM이 뜬 뒤부터만 저장한다
#   (같은 이미지가 연달아 돌면 컨테이너가 재사용돼 이전 실행 로그가 섞였다, 15-20절).
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f8}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 프로필수정/s
CONDS="Pnew20 planus-loadtest-app:prof-new 20
Pold20 planus-loadtest-app:prof-old 20"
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
  docker inspect planus-loadtest-app-1 --format '{{.Config.Image}} {{.Image}} started={{.State.StartedAt}}' > "loadtest/results/$run/image.txt"
  docker logs --since "$(docker inspect planus-loadtest-app-1 --format '{{.State.StartedAt}}')" planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3 4 5 6 7 8}; do
  while read -r -u 3 name img rate; do
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용(ONLY=Pold20 ROUNDS=3)
    run "$name" "$img" "$rate" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
