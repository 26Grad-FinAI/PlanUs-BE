#!/usr/bin/env bash
# 개선 전후 번갈아 재기 (#189, 186-experiment-log 13절). 기준선(base)과 개선(idx)을 같은 시간대에 섞어 돌린다.
#   bash loadtest/batch-ab.sh            # stress·spike 각 3회 × 2 변형 = 12회, 약 4시간
# - 변형은 이미지(APP_IMAGE)와 템플릿 DB(TEMPLATE)로 고른다. 데이터 MD5는 같고 스키마만 다르다.
# - 앞뒤 순서를 쌍마다 뒤집어(AB, BA, AB …) 발열·시간대 효과가 한쪽에 쌓이지 않게 한다.
# - 실행 사이 3분 휴식, 측정 중 Grafana 는 멈춘다(#186 0-2와 같다).
set -u
cd "$(dirname "$0")/.."
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 형식: "<종류> <n> <첫 변형> <둘째 변형>"
PAIRS=(
  "stress 1 base idx" "spike 1 idx base"
  "stress 2 idx base" "spike 2 base idx"
  "stress 3 base idx" "spike 3 idx base"
)
[ -n "${ONLY:-}" ] && PAIRS=("$ONLY")   # 일부만 다시 잴 때. 예: ONLY="stress 2 idx base"
for p in "${PAIRS[@]}"; do
  read -r kind n first second <<< "$p"
  for v in "$first" "$second"; do
    if [ "$v" = base ]; then image=planus-loadtest-app:base; tpl=planus_template; else image=planus-loadtest-app:idx; tpl=planus_template_idx; fi
    APP_IMAGE="$image" TEMPLATE="$tpl" bash loadtest/run.sh "$kind" "ab-$v-$kind-$n" || { echo "중단: ab-$v-$kind-$n"; exit 1; }
    echo "쉬는 중 3분"; sleep 180
  done
done
echo BATCH-DONE
