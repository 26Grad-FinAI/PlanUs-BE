#!/usr/bin/env bash
# #189 idx 고정 도착률 상한 닫기 (186-experiment-log 13-13). idx 140 세션/s 3회 × 5분. 약 50분.
#   RATE=150 bash loadtest/batch-ab5.sh 로 다른 비율, ROUNDS="4 5" 로 2/3 때의 추가 실행
set -u
cd "$(dirname "$0")/.."
RATE_="${RATE:-140}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
for i in ${ROUNDS:-1 2 3}; do
  APP_IMAGE=planus-loadtest-app:idx TEMPLATE=planus_template_idx RATE="$RATE_" DURATION=5m bash loadtest/run.sh load "ab-idx-fixed-$RATE_-$i" || { echo "중단: ab-idx-fixed-$RATE_-$i"; exit 1; }
  echo "쉬는 중 3분"; sleep 180
done
echo BATCH-DONE
