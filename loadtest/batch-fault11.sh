#!/usr/bin/env bash
# #221 프로필 저장 풀 교착 재측정 (186-experiment-log 15-31절).
#   주 비교: 수정 전(prof-old, 8a592bd) 대 현재 코드(cur, develop a3fcdc5: 5166b50·98e15dd 포함).
#     15-21과 같은 조건(무관 API 60세션/s 5분, 프로필 수정 20/s 60초부터 4분, 외부 정상, 덤프 90~210초 5회).
#     OSIV는 양쪽 모두 켠다(osiv-on 덮어쓰기 파일). 라운드마다 순서를 뒤집는다(홀수: cur → old, 짝수: old → cur), 8라운드 16회.
#   회귀 확인: 주 비교가 끝난 뒤 현재 코드 + OSIV 끔(실제 설정) 3회.
#   PART="main reg"(기본 둘 다), ONLY=<조건 이름>, ROUNDS 로 골라 다시 잰다(무효 실행 재측정용).
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f11}"
ON=loadtest/docker-compose.osiv-on.yml; OFF=loadtest/docker-compose.osiv-off.yml
OLD=planus-loadtest-app:prof-old; CUR=planus-loadtest-app:cur
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT

# 실행 하나. $1 조건 이름 $2 이미지 $3 덮어쓰기 파일 $4 회차
run() {
  local name="$1" img="$2" ov="$3" i="$4" run="$TAG-$1-$4"
  [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || return 0
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done ) & local DUMPER=$!
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=profile FAULT_MODE=ok FAULT_RATE=20 RATE=60 DURATION=5m \
    bash loadtest/run.sh load "$run" "$ov" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker inspect planus-loadtest-app-1 --format '{{.Config.Image}} {{.Image}} started={{.State.StartedAt}}' > "loadtest/results/$run/image.txt"
  echo "SPRING_JPA_OPEN_IN_VIEW=$(docker exec planus-loadtest-app-1 printenv SPRING_JPA_OPEN_IN_VIEW)" > "loadtest/results/$run/osiv.txt"
  docker exec planus-loadtest-app-1 sha256sum /app/app.jar > "loadtest/results/$run/jar.txt" 2>&1 || true
  docker logs --since "$(docker inspect planus-loadtest-app-1 --format '{{.State.StartedAt}}')" planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}

main() {
  for i in ${ROUNDS:-1 2 3 4 5 6 7 8}; do
    if [ $((i % 2)) -eq 1 ]; then
      run Pcur20 "$CUR" "$ON" "$i"; run Pold20 "$OLD" "$ON" "$i"
    else
      run Pold20 "$OLD" "$ON" "$i"; run Pcur20 "$CUR" "$ON" "$i"
    fi
  done
}
reg() {
  for i in ${ROUNDS:-1 2 3}; do run Pcur20off "$CUR" "$OFF" "$i"; done
}

for p in ${PART:-main reg}; do "$p" </dev/null; done
echo BATCH-DONE
