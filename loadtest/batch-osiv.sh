#!/usr/bin/env bash
# #210 OSIV 끄기 전후 측정 (186-experiment-log 15-27절). 변인은 SPRING_JPA_OPEN_IN_VIEW 하나(같은 이미지, compose 덮어쓰기 파일).
#   E1 처리량·꼬리: osiv-off 이미지, 무관 API 고정 도착률 140세션/s 5분. 켬/끔을 라운드마다 순서를 뒤집어 번갈아 3라운드(6회).
#   E2 메일 SMTP 장애: mail-tx 이미지(메일을 트랜잭션 밖으로만 옮긴 변형, 동기 발송, 타임아웃 없음), 15-17과 같은 조건. 켬/끔 2라운드(4회).
#   E3 AI 제출 거부 버스트: prof-new 이미지(afterCommit 안 REQUIRES_NEW), 15-25와 같은 조건. 켬 1회(같은 날 대조) + 끔 3회.
#   EXP="E1 E2 E3"(기본 전부), ONLY=<조건 이름>, ROUNDS 로 골라 다시 잰다(무효 실행 재측정용).
set -u
cd "$(dirname "$0")/.."
TPL="${TEMPLATE:-planus_template_idx}"; TAG="${TAG:-ab-osiv}"
ON=loadtest/docker-compose.osiv-on.yml; OFF=loadtest/docker-compose.osiv-off.yml
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT

# 실행 하나. $1 실험 $2 조건 이름 $3 이미지 $4 덮어쓰기 파일 $5 회차, 나머지는 run.sh 에 넘길 환경 변수(KEY=VALUE)
run() {
  local exp="$1" name="$2" img="$3" ov="$4" i="$5"; shift 5
  local run="$TAG-$name-$i" DUMPER=""
  [ -z "${ONLY:-}" ] || [ "$name" = "$ONLY" ] || return 0
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  rm -f "loadtest/results/$run/start.txt"
  if [ "$exp" = E3 ]; then   # 15-25와 같은 덤프 시각(버스트 전 90초 + 뒤 4회)
    ( for _ in $(seq 1 600); do [ -f "loadtest/results/$run/start.txt" ] && break; sleep 2; done
      s=$(date +%s)
      for t in 90 120 150 180 210; do
        while [ $(( $(date +%s) - s )) -lt "$t" ]; do sleep 1; done
        docker kill -s QUIT planus-loadtest-app-1 >/dev/null 2>&1 || true
      done ) & DUMPER=$!
  fi
  env APP_IMAGE="$img" TEMPLATE="$TPL" DURATION=5m "$@" bash loadtest/run.sh load "$run" "$ov" \
    || { [ -n "$DUMPER" ] && kill "$DUMPER" 2>/dev/null; echo "중단: $run"; exit 1; }
  [ -n "$DUMPER" ] && wait "$DUMPER" 2>/dev/null
  docker inspect planus-loadtest-app-1 --format '{{.Config.Image}} {{.Image}} started={{.State.StartedAt}}' > "loadtest/results/$run/image.txt"
  echo "SPRING_JPA_OPEN_IN_VIEW=$(docker exec planus-loadtest-app-1 printenv SPRING_JPA_OPEN_IN_VIEW)" > "loadtest/results/$run/osiv.txt"
  docker logs --since "$(docker inspect planus-loadtest-app-1 --format '{{.State.StartedAt}}')" planus-loadtest-app-1 > "loadtest/results/$run/app.log" 2>&1 || true
  curl -s http://127.0.0.1:18099/admin/stats > "loadtest/results/$run/stub-stats.json" || true
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null || true
  echo "쉬는 중 3분"; sleep 180
}

E1() {  # 순서를 라운드마다 뒤집는다(1: 켬→끔, 2: 끔→켬, 3: 켬→끔)
  local img=planus-loadtest-app:osiv-off
  for i in ${ROUNDS:-1 2 3}; do
    if [ $((i % 2)) -eq 1 ]; then
      run E1 on-140 "$img" "$ON" "$i" RATE=140; run E1 off-140 "$img" "$OFF" "$i" RATE=140
    else
      run E1 off-140 "$img" "$OFF" "$i" RATE=140; run E1 on-140 "$img" "$ON" "$i" RATE=140
    fi
  done
}
E2() {
  local img=planus-loadtest-app:mail-tx f="FAULT_TARGET=mail FAULT_MODE=delay FAULT_DELAY=120 FAULT_RATE=2"
  for i in ${ROUNDS:-1 2}; do
    if [ $((i % 2)) -eq 1 ]; then
      run E2 mail-on "$img" "$ON" "$i" RATE=60 $f; run E2 mail-off "$img" "$OFF" "$i" RATE=60 $f
    else
      run E2 mail-off "$img" "$OFF" "$i" RATE=60 $f; run E2 mail-on "$img" "$ON" "$i" RATE=60 $f
    fi
  done
}
E3() {
  local img=planus-loadtest-app:prof-new f="FAULT_TARGET=profile FAULT_MODE=delay FAULT_DELAY=30 FAULT_RATE=20 FAULT_BURST=40 FAULT_BURST_AT_S=100"
  for i in ${ROUNDS:-1 2 3}; do
    [ "$i" -eq 1 ] && run E3 burst-on "$img" "$ON" "$i" RATE=60 $f
    run E3 burst-off "$img" "$OFF" "$i" RATE=60 $f
  done
}

E4() {  # 15-29 회귀 확인: 현재 코드(osiv-off 이미지, #208·#209 수정 포함) + OSIV 끔을 E2·E3과 같은 장애 조건에서. 각 2회
  local img=planus-loadtest-app:osiv-off
  local fb="FAULT_TARGET=profile FAULT_MODE=delay FAULT_DELAY=30 FAULT_RATE=20 FAULT_BURST=40 FAULT_BURST_AT_S=100"
  local fm="FAULT_TARGET=mail FAULT_MODE=delay FAULT_DELAY=120 FAULT_RATE=2"
  for i in ${ROUNDS:-1 2}; do
    run E3 cur-burst-off "$img" "$OFF" "$i" RATE=60 $fb   # E3과 같은 덤프 시각
    run E2 cur-mail-off "$img" "$OFF" "$i" RATE=60 $fm
  done
}

for e in ${EXP:-E1 E2 E3}; do "$e" </dev/null; done
echo BATCH-DONE
