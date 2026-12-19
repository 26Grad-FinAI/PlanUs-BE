#!/usr/bin/env bash
# v2 기준선 배치 (#186). 약 2시간 30분. 전원 연결·덮개 열림·Windows '최고 성능' 모드에서 돌린다(T18).
#   bash loadtest/batch-baseline.sh
# - 순서를 섞는다: 같은 종류를 연달아 돌리면 발열로 뒤쪽 실행이 체계적으로 불리해진다(3차 리뷰 ⑧).
# - 실행 사이에 3분 쉰다: 클럭이 정격으로 돌아올 시간. 클럭은 k6-process.csv 의 cpu_perf_pct 로 남는다.
set -u
cd "$(dirname "$0")/.."
# 측정 중에는 Grafana 를 띄우지 않는다. 대시보드를 볼 때마다 Prometheus 쿼리와 브라우저 렌더링이 같은 PC CPU 를 쓴다.
# 결과는 끝난 뒤 stages.py 로 본다.
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
DEVMEM=loadtest/docker-compose.dev-memory.yml
RUNS=(
  "stress base-stress-1" "spike base-spike-1" "spike devmem-spike-1 $DEVMEM"
  "stress base-stress-2" "spike base-spike-2" "spike devmem-spike-2 $DEVMEM"
  "stress base-stress-3" "spike base-spike-3" "spike devmem-spike-3 $DEVMEM"
  "stress devmem-stress-1 $DEVMEM"
)
for r in "${RUNS[@]}"; do
  # shellcheck disable=SC2086
  bash loadtest/run.sh $r || { echo "중단: $r"; exit 1; }
  echo "쉬는 중 3분"; sleep 180
done
echo BATCH-DONE
