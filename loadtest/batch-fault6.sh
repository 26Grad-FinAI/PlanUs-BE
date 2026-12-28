#!/usr/bin/env bash
# #188 비밀번호 재설정 메일 SMTP 장애 재측정 (186-experiment-log 15-17절).
#   Mold: mail-old(수정 전, 트랜잭션 안에서 동기 발송, SMTP 타임아웃 없음)   SMTP 인사말 120초 지연, 재설정 요청 2/s
#   Mtx : mail-tx(트랜잭션 밖으로만 옮긴 변형, 동기 발송, 타임아웃 없음)       같은 조건 — open-in-view 영향 확인용
#   Mnew: mail-new(수정 후, 커밋 뒤 메일 전용 스레드 + SMTP 타임아웃 5초)      같은 조건
#   OKnew: mail-new, SMTP 정상 2/s (회귀 확인)
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f6}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 모드 도착률 지연 최대라운드
CONDS="Mold planus-loadtest-app:mail-old delay 2 120 3
Mnew planus-loadtest-app:mail-new delay 2 120 3
Mtx planus-loadtest-app:mail-tx delay 2 120 2
OKnew planus-loadtest-app:mail-new ok 2 120 1"
run() {
  local name="$1" img="$2" mode="$3" rate="$4" delay="$5" i="$6" run="$TAG-$1-$6"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=mail FAULT_MODE="$mode" FAULT_DELAY="$delay" FAULT_RATE="$rate" RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { echo "중단: $run"; exit 1; }
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  docker logs planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2 3}; do
  while read -r -u 3 name img mode rate delay maxr; do
    [ "$i" -le "$maxr" ] || continue
    [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || continue   # 무효 실행 재측정용
    run "$name" "$img" "$mode" "$rate" "$delay" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
