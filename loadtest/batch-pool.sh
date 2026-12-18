#!/usr/bin/env bash
# #193 Hikari 풀 10 vs 20 번갈아 재기 (186-experiment-log 14절). idx 이미지, 고정 도착률 5분. 3라운드 × 3실행 ≈ 2시간 30분.
# 라운드: (140 세션/s 풀10, 풀20 — 홀수 라운드는 풀10 먼저, 짝수는 풀20 먼저), 그 다음 풀20 150 세션/s. 실행 사이 3분 휴식, Grafana 는 멈춘다.
#   ROUNDS="4 5" 로 2/3 통과 단계의 추가 실행(0-4)
set -u
cd "$(dirname "$0")/.."
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
run() { # 풀 비율 라운드
  local pool="$1" rate="$2" i="$3"
  APP_IMAGE=planus-loadtest-app:idx TEMPLATE=planus_template_idx HIKARI_MAX="$pool" RATE="$rate" DURATION=5m \
    bash loadtest/run.sh load "ab-idx-p$pool-fixed-$rate-$i" || { echo "중단: ab-idx-p$pool-fixed-$rate-$i"; exit 1; }
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  if [ $((i % 2)) -eq 1 ]; then run 10 140 "$i"; run 20 140 "$i"; else run 20 140 "$i"; run 10 140 "$i"; fi
  run 20 150 "$i"
done
echo BATCH-DONE
