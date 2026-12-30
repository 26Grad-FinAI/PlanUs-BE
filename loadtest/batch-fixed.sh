#!/usr/bin/env bash
# 고정 도착률 배치 (#186, 0-4). 단계형 판정 R 이 나온 뒤 돌린다. 약 1시간 20분.
#   bash loadtest/batch-fixed.sh <R> [실행 이름 접두어]
# R 과 R+10 을 번갈아 각 3회 × 5분. 실행 사이 3분 휴식. 측정 중 Grafana 는 멈춘다.
set -u
cd "$(dirname "$0")/.."
R="$1"; P="${2:-base-fixed}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
for i in ${ROUNDS:-1 2 3}; do   # 2/3 통과면 ROUNDS="4 5" 로 더 잰다(0-4)
  for rate in "$R" "$((R + 10))"; do
    RATE="$rate" DURATION=5m bash loadtest/run.sh load "$P-$rate-$i" || { echo "중단: $P-$rate-$i"; exit 1; }
    echo "쉬는 중 3분"; sleep 180
  done
done
echo BATCH-DONE
