#!/usr/bin/env bash
# #188 외부 의존성 장애 주입 번갈아 재기 (186-experiment-log 15절). 대상 2개 × (통제, 장애) × 3라운드 = 12회, 약 3시간 20분.
#   통제(ok): 가짜 외부 서버가 정상. 장애(delay): 60초부터 4분간 30초 지연. 두 경우 모두 같은 장애 대상 호출 흐름(FAULT_RATE/s)이 있다.
#   무관한 API 부하는 고정 도착률 RATE(기본 60 세션/s). 라운드마다 통제/장애 순서를 뒤집고 대상은 kakao → aihealth 순.
#   TARGETS="kakao" 처럼 대상을 줄일 수 있다(개선 후 재측정, 15-6).
#   APP_IMAGE/TEMPLATE 로 개선 전후 이미지를 고른다(기본: 개선 전 = develop 코드의 idx 이미지).
set -u
cd "$(dirname "$0")/.."
IMG="${APP_IMAGE:-planus-loadtest-app:idx}"; TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-fault}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
run() { # 대상 모드 라운드
  local target="$1" mode="$2" i="$3" rate=5
  [ "$target" = aihealth ] && rate=2
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  APP_IMAGE="$IMG" TEMPLATE="$TPL" FAULT_TARGET="$target" FAULT_MODE="$mode" FAULT_DELAY=30 FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$TAG-$target-$mode-$i" || { echo "중단: $TAG-$target-$mode-$i"; exit 1; }
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$TAG-$target-$mode-$i/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  if [ $((i % 2)) -eq 1 ]; then first=ok; second=delay; else first=delay; second=ok; fi
  for target in ${TARGETS:-kakao aihealth}; do
    run "$target" "$first" "$i"; run "$target" "$second" "$i"
  done
done
echo BATCH-DONE
