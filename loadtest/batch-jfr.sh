#!/usr/bin/env bash
# #193 앱 CPU 사용처 진단 (186-experiment-log 14-5). idx 이미지, 풀 10, 고정 도착률 140 세션/s 5분, JFR(profile) 녹화. 약 15분.
# 성능 측정이 아니라 진단 실행이다(JFR 오버헤드 약 1~2%). 유효성 규칙은 같이 적용한다.
#   녹화 파일은 컨테이너를 정상 종료할 때 쓰여(dumponexit) docker cp 로 받는다 → loadtest/results/<이름>/rec.jfr
set -u
cd "$(dirname "$0")/.."
N="${1:-ab-idx-jfr-140-1}"
docker compose -f loadtest/docker-compose.yml stop grafana >/dev/null
trap 'docker compose -f loadtest/docker-compose.yml start grafana >/dev/null' EXIT
APP_JFR="-XX:StartFlightRecording=settings=profile,filename=/tmp/rec.jfr,dumponexit=true,maxage=8m" \
APP_IMAGE=planus-loadtest-app:idx TEMPLATE=planus_template_idx RATE=140 DURATION=5m \
  bash loadtest/run.sh load "$N" || { echo "중단: $N"; exit 1; }
docker stop -t 60 planus-loadtest-app-1 >/dev/null
docker cp planus-loadtest-app-1:/tmp/rec.jfr "loadtest/results/$N/rec.jfr" && ls -la "loadtest/results/$N/rec.jfr"
echo BATCH-DONE
