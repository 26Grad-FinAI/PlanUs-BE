#!/usr/bin/env bash
# #188 장애 주입 2차 (186-experiment-log 15-9절). 조건 8개를 라운드마다 돌린다. 1·2라운드 8회씩, 3라운드 3회 = 19회, 약 5시간 30분.
#   A20/A40: kakao 지연, 로그인 도착률 20·40/s (개선 후 코드의 스레드 점유 한계)   A40ok: 같은 도착률의 통제
#   B: aihealth 지연 120초 (스레드 점유 포화)   C*: error500·drop (빠른 실패)
# 무관한 API 부하는 15-2와 같은 고정 도착률 60세션/s, 장애는 60초 뒤부터 4분.
set -u
cd "$(dirname "$0")/.."
IMG="${APP_IMAGE:-planus-loadtest-app:fix}"; TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f2}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 대상 모드 도착률 지연(초) 라운드 (1=1·2라운드만, 3=1~3라운드)
CONDS="A20 kakao delay 20 8 3
A40 kakao delay 40 8 3
A40ok kakao ok 40 8 2
B aihealth delay 2 120 3
Ck500 kakao error500 5 30 2
Cdrop kakao drop 5 30 2
Ah500 aihealth error500 2 30 2
Ahdrop aihealth drop 2 30 2"
run() { # 이름 대상 모드 도착률 지연 라운드
  local name="$1" target="$2" mode="$3" rate="$4" delay="$5" i="$6"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  APP_IMAGE="$IMG" TEMPLATE="$TPL" FAULT_TARGET="$target" FAULT_MODE="$mode" FAULT_DELAY="$delay" FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$TAG-$name-$i" || { echo "중단: $TAG-$name-$i"; exit 1; }
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$TAG-$name-$i/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  while read -r -u 3 name target mode rate delay maxr; do   # fd 3: run 안의 docker·k6 가 표준입력을 먹지 않게
    [ "$i" -le "$maxr" ] || continue
    run "$name" "$target" "$mode" "$rate" "$delay" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
