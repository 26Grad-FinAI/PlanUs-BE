#!/usr/bin/env bash
# #189 남은 stress 측정 (186-experiment-log 13-9). 약 3시간 30분.
#   - 기준선 stress 4·5회: 100단계가 2/3이라 5회 중 4회 이상 규칙(0-4)에 필요한 추가 2회. STRESS_MAX=120, 첫 3회와 같은 조건
#   - idx stress240 1~3회: 120까지 3/3 통과해 상한 규칙(0-4)이 발동. STRESS_MAX=240
# 순서는 (base-4, idx240-1), (idx240-2, base-5), idx240-3 으로 앞뒤를 뒤집는다. 실행 사이 3분 휴식, Grafana 는 멈춘다.
set -u
cd "$(dirname "$0")/.."
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
RUNS=(
  "ab-base-stress-4 base 120" "ab-idx-stress240-1 idx 240"
  "ab-idx-stress240-2 idx 240" "ab-base-stress-5 base 120"
  "ab-idx-stress240-3 idx 240"
)
for p in "${RUNS[@]}"; do
  read -r name v smax <<< "$p"
  if [ "$v" = base ]; then image=planus-loadtest-app:base; tpl=planus_template; else image=planus-loadtest-app:idx; tpl=planus_template_idx; fi
  APP_IMAGE="$image" TEMPLATE="$tpl" STRESS_MAX="$smax" bash loadtest/run.sh stress "$name" || { echo "중단: $name"; exit 1; }
  echo "쉬는 중 3분"; sleep 180
done
echo BATCH-DONE
