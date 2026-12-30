#!/usr/bin/env bash
# #189 2단계: 고정 도착률 번갈아 재기 (186-experiment-log 13-11). 기준선 100·110, idx 120·130 세션/s, 각 3회 × 5분. 약 3시간 30분.
# 라운드마다 (낮은 부하 쌍, 높은 부하 쌍) 순서로, 쌍 안에서 base/idx 순서를 라운드마다 뒤집는다. 실행 사이 3분 휴식, Grafana 는 멈춘다.
#   ROUNDS="4 5" 로 2/3 통과 단계의 추가 실행(0-4)을 잴 수 있다.
set -u
cd "$(dirname "$0")/.."
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
run() { # 변형 비율 라운드
  local v="$1" rate="$2" i="$3" image tpl
  if [ "$v" = base ]; then image=planus-loadtest-app:base; tpl=planus_template; else image=planus-loadtest-app:idx; tpl=planus_template_idx; fi
  APP_IMAGE="$image" TEMPLATE="$tpl" RATE="$rate" DURATION=5m bash loadtest/run.sh load "ab-$v-fixed-$rate-$i" || { echo "중단: ab-$v-fixed-$rate-$i"; exit 1; }
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  if [ $((i % 2)) -eq 1 ]; then first=base; second=idx; else first=idx; second=base; fi
  for pair in "100 120" "110 130"; do
    set -- $pair; b=$1; x=$2
    for v in $first $second; do
      if [ "$v" = base ]; then run base "$b" "$i"; else run idx "$x" "$i"; fi
    done
  done
done
echo BATCH-DONE
