#!/usr/bin/env bash
# #189 기준선 stress 4회 재측정 (186-experiment-log 13-10). ab-base-stress-4 가 paging INVALID(8샘플, 기준 <5)라 규칙대로 버리고 다시 잰다. 약 35분.
set -u
cd "$(dirname "$0")/.."
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
APP_IMAGE=planus-loadtest-app:base TEMPLATE=planus_template STRESS_MAX=120 bash loadtest/run.sh stress ab-base-stress-4 || { echo "중단: ab-base-stress-4"; exit 1; }
echo BATCH-DONE
