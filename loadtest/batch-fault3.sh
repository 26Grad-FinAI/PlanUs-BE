#!/usr/bin/env bash
# #188 후속 3: A40ok(정상 응답 40/s 로그인)가 왜 100% 실패했는가 (186-experiment-log 15-11절).
# 가설 H: 신규 가입 시 로그인 트랜잭션이 커넥션 1개를 쥔 채 UserAccountPersister(REQUIRES_NEW)가 2번째를 요구해 풀 교착.
#   X1: 개선 후 이미지(fix), 사용자 200   X2: 개선 전 이미지(idx), 사용자 200   X3: fix, 사용자 5 (동시 신규 가입 < 풀 크기)
# 외부 장애는 넣지 않는다(mode=ok). 로그인 40/s + 무관 API 60세션/s. 측정 중 SIGQUIT 로 스레드 덤프를 5번 뜨고 앱 로그를 저장한다.
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-f3}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
# 이름 이미지 사용자수
CONDS="X1 planus-loadtest-app:fix 200
X2 planus-loadtest-app:idx 200
X3 planus-loadtest-app:fix 5"
run() { # 이름 이미지 사용자수 라운드
  local name="$1" img="$2" users="$3" i="$4" run="$TAG-$1-$4"
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  ( # 부하 시작(start.txt) 뒤 90·120·150·180·210초에 스레드 덤프(장애 구간은 +60초부터)
    for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
    s=$(date +%s)
    for t in 90 120 150 180 210; do
      while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
      docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
    done
  ) & local DUMPER=$!
  STUB_USERS="$users" APP_IMAGE="$img" TEMPLATE="$TPL" FAULT_TARGET=kakao FAULT_MODE=ok FAULT_DELAY=8 FAULT_RATE=40 RATE="${RATE:-60}" DURATION=5m \
    bash loadtest/run.sh load "$run" || { kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  wait "$DUMPER" 2>/dev/null
  docker logs planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}
for i in ${ROUNDS:-1 2}; do
  while read -r -u 3 name img users; do
    run "$name" "$img" "$users" "$i" </dev/null || exit 1
  done 3<<<"$CONDS"
done
echo BATCH-DONE
