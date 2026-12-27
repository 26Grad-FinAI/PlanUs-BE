#!/usr/bin/env bash
# 사후 보조 확인(사전 등록 아님): mail-tx 를 open-in-view 켬/끔으로 띄워 SMTP 60초 지연 중 Hikari 사용 수를 본다
set -u
mkdir -p "${OUT:-/tmp/osiv}"
cd "$(dirname "$0")/../../../.."
OV=${OUT:-/tmp/osiv}/override.yml
for osiv in true false; do
  printf 'services:\n  app:\n    environment:\n      SPRING_JPA_OPEN_IN_VIEW: "%s"\n' "$osiv" > $OV
  APP_IMAGE=planus-loadtest-app:mail-tx docker compose -f loadtest/docker-compose.yml -f $OV up -d --force-recreate app >/dev/null 2>&1
  for i in $(seq 1 90); do curl -sf http://127.0.0.1:19091/actuator/health >/dev/null && break; sleep 2; done
  docker exec planus-loadtest-app-1 printenv SPRING_JPA_OPEN_IN_VIEW
  curl -s -X POST "http://127.0.0.1:18099/admin/mode?mode=delay&delay=60" >/dev/null
  for n in $(seq 1 15); do
    curl -s -o /dev/null -w "%{http_code} %{time_total}\n" -m 90 -H 'Content-Type: application/json' \
      -d "{\"email\":\"lt$n@loadtest.planus\"}" http://127.0.0.1:18080/api/auth/password-reset/send >> ${OUT:-/tmp/osiv}/resp-$osiv.txt &
  done
  sleep 10
  echo "osiv=$osiv after 10s:"; curl -s http://127.0.0.1:19091/actuator/prometheus | grep -E '^hikaricp_connections_(active|pending)\{'
  echo "stub: $(curl -s http://127.0.0.1:18099/admin/stats)"
  wait
  echo "responses:"; sort ${OUT:-/tmp/osiv}/resp-$osiv.txt | awk '{print $1}' | uniq -c
  curl -s -X POST http://127.0.0.1:18099/admin/reset >/dev/null
done
APP_IMAGE=planus-loadtest-app:mail-new docker compose -f loadtest/docker-compose.yml up -d --force-recreate app >/dev/null 2>&1
