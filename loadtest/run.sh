#!/usr/bin/env bash
# 표준 실행 절차 (#186). 실행마다 같은 출발점에서 시작한다.
#   loadtest/run.sh <profile> <실행 이름> [추가 compose 파일]
#   예) loadtest/run.sh stress base-stress-1
#       loadtest/run.sh spike  devmem-spike-1 loadtest/docker-compose.dev-memory.yml
#
# 1) DB를 템플릿(planus_template)으로 되돌린다     — 이전 실행이 더한 행 제거
# 2) DB·앱 재시작, CHECKPOINT                       — 캐시·JIT를 매번 같은 상태에서 시작
# 3) 예열: 초당 20세션 3분                          — JIT·커넥션 풀·DB 캐시를 평상시 수준으로
# 4) pg_stat_statements 초기화                     — 예열·이전 실행의 쿼리를 빼고 이 실행만
# 5) 측정 (k6 → 요약 JSON + Prometheus remote write, 컨테이너 샘플러)
# 6) 쿼리 통계, 앱 재시작·OOM 여부 기록
# 7) 유효성 판정: 절전·전원 분리·버린 반복·k6 포화·(기준선) 앱 재시작이 있었으면 INVALID (validity.txt)
#
# 앱 코드나 application-loadtest.yaml 을 바꿨으면 먼저 ./gradlew bootJar 와 docker compose build app 을 한다.
#
# 전제: 전원 연결, 노트북 덮개 열림, Windows 전원 모드 '최고 성능'. 배터리면 시작하지 않는다(T18).
set -euo pipefail
export MSYS_NO_PATHCONV=1
PROFILE="$1"; RUN="$2"; EXTRA="${3:-}"
STRESS_MAX="${STRESS_MAX:-120}"   # stress 최고 단계(0-4 상한 규칙)
RATE="${RATE:-20}"                # load(고정 도착률)·spike 의 도착률
DURATION="${DURATION:-5m}"
TEMPLATE="${TEMPLATE:-planus_template}"   # 코드 버전마다 따로 만든 템플릿 DB (0-2)
ASOF="${ASOF:-2026-12-06}"   # seed.sql 의 asof 와 같게
C="docker compose -f loadtest/docker-compose.yml${EXTRA:+ -f $EXTRA}"
OUT="loadtest/results/$RUN"
mkdir -p "$OUT"
if ! powershell -NoProfile -File loadtest/analysis/power.ps1 -Mode pre > "$OUT/power-pre.txt"; then
  cat "$OUT/power-pre.txt"; echo "[$RUN] 전원이 연결돼 있지 않아 측정하지 않는다 (T18)" >&2; exit 2
fi
psql_db() { $C exec -T db psql -U planus -v ON_ERROR_STOP=1 "$@"; }
# k6 는 컨테이너에서 돌린다(T23). 이름을 고정해 sample-k6.ps1 이 사용량을 읽는다
K6_NAME=planus-loadtest-k6
k6c() { docker rm -f "$K6_NAME" >/dev/null 2>&1 || true; $C --profile k6 run --rm -T --name "$K6_NAME" k6 "$@"; }
wait_app() {
  for _ in $(seq 1 100); do
    [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:19091/actuator/health)" = 200 ] && return 0
    sleep 3
  done
  echo "앱이 뜨지 않음" >&2; exit 1
}

echo "[$RUN] 1) DB 되돌리기"
$C stop app >/dev/null
psql_db -d postgres -c "DROP DATABASE IF EXISTS planus WITH (FORCE)" -c "CREATE DATABASE planus TEMPLATE $TEMPLATE" >/dev/null
echo "[$RUN] 2) DB·앱 재시작"
$C restart db >/dev/null
until $C exec -T db pg_isready -U planus -d planus >/dev/null 2>&1; do sleep 1; done
psql_db -d planus -c "CHECKPOINT" >/dev/null
$C up -d app >/dev/null
wait_app
if ! bash loadtest/analysis/env-check.sh "$C" "$OUT/env-pre.txt" >/dev/null; then
  grep FAIL "$OUT/env-pre.txt" >&2; echo "[$RUN] 측정 환경 조건을 만족하지 않아 측정하지 않는다 (env-pre.txt)" >&2; exit 3
fi
echo "[$RUN] 3) 예열"
k6c run -q -e ASOF="$ASOF" -e PROFILE=load -e RATE=20 -e DURATION=3m -e OUT="/results/$RUN/warmup-summary.json" /scripts/planus.js > "$OUT/warmup.txt" 2>&1 || true
echo "[$RUN] 4) 통계 초기화"
psql_db -d planus -c "SELECT pg_stat_statements_reset()" >/dev/null
echo "[$RUN] 5) 측정 $PROFILE"
bash loadtest/analysis/sample.sh "$OUT/containers.csv" & SAMPLER=$!
powershell -NoProfile -File loadtest/analysis/sample-k6.ps1 -Out "$OUT/k6-process.csv" &
date +%s > "$OUT/start.txt"
echo "profile=$PROFILE rate=$RATE duration=$DURATION stress_max=$STRESS_MAX template=$TEMPLATE hikari_max=${HIKARI_MAX:-10} fault=${FAULT_TARGET:-none}/${FAULT_MODE:-ok}/${FAULT_DELAY:-30}/${FAULT_RATE:-5} burst=${FAULT_BURST:-0}@${FAULT_BURST_AT_S:-100} extra=$EXTRA" > "$OUT/params.txt"
k6c run -q -e ASOF="$ASOF" -e PROFILE="$PROFILE" -e RATE="$RATE" -e DURATION="$DURATION" -e STRESS_MAX="$STRESS_MAX" -e OUT="/results/$RUN/k6-summary.json" \
  -e FAULT_TARGET="${FAULT_TARGET:-}" -e FAULT_MODE="${FAULT_MODE:-ok}" -e FAULT_DELAY="${FAULT_DELAY:-30}" -e FAULT_RATE="${FAULT_RATE:-5}" \
  -e FAULT_BURST="${FAULT_BURST:-0}" -e FAULT_BURST_AT_S="${FAULT_BURST_AT_S:-100}" \
  -o experimental-prometheus-rw --tag run="$RUN" /scripts/planus.js > "$OUT/k6.txt" 2>&1 || true
date +%s > "$OUT/end.txt"
kill "$SAMPLER" 2>/dev/null || true
echo "[$RUN] 6) 기록"
psql_db -d planus -c "SELECT calls, round(total_exec_time::numeric) total_ms, round(mean_exec_time::numeric,2) mean_ms,
  round((100*total_exec_time/sum(total_exec_time) over())::numeric,1) pct, rows/greatest(calls,1) rows_per_call,
  left(regexp_replace(query,'\s+',' ','g'),160) q
  FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname='planus')
  ORDER BY total_exec_time DESC LIMIT 12" > "$OUT/pg-stat-statements.txt"
docker inspect planus-loadtest-app-1 --format 'restarts={{.RestartCount}} oom={{.State.OOMKilled}} running={{.State.Running}}' > "$OUT/app-state.txt"
echo "[$RUN] 7) 유효성"
{
  ok=1
  powershell -NoProfile -File loadtest/analysis/power.ps1 -Mode post -Start "$(cat "$OUT/start.txt")" -End "$(cat "$OUT/end.txt")" || ok=0
  dropped=$(python -c "import json,sys; m=json.load(open(sys.argv[1],encoding='utf-8'))['metrics']; print(int(m.get('dropped_iterations',{}).get('values',{}).get('count',0)))" "$OUT/k6-summary.json" 2>/dev/null || echo "?")
  echo "dropped_iterations=$dropped"
  [ "$dropped" = "0" ] || ok=0
  # 부하 발생기의 임시 포트·파일 핸들 고갈: 요청이 서버에 닿지 못했으므로 1건이라도 있으면 무효 (0-4, T21)
  portx=$(grep -cE 'cannot assign requested address|too many open files' "$OUT/k6.txt" || true)
  echo "port_exhaustion_errors=$portx"
  [ "$portx" = "0" ] || ok=0
  # 부하 발생기 포화: k6 CPU 평균이 PC 전체(18스레드 = 1,800%)의 50% 이상이면 k6가 병목일 수 있다 (0-4, 가정)
  k6cpu=$(python -c "import csv,sys; v=[float(r['k6_cpu_pct']) for r in csv.DictReader(open(sys.argv[1],encoding='utf-8-sig')) if r['k6_cpu_pct']]; print(round(sum(v)/len(v)) if v else -1)" "$OUT/k6-process.csv" 2>/dev/null || echo "?")
  echo "k6_cpu_avg_pct=$k6cpu"
  { [ "$k6cpu" != "?" ] && [ "$k6cpu" -lt 900 ]; } || ok=0
  # PC 메모리 부족: Windows 가용 메모리 < 1GB 인 표본이 있거나, 하드 폴트(Pages Input/sec) > 1,000 이 10초(5표본) 이상 이어지면 무효 (0-4)
  memv=$(python -c "
import csv,sys
r=[x for x in csv.DictReader(open(sys.argv[1],encoding='utf-8-sig')) if x.get('win_avail_mib')]
mn=min(float(x['win_avail_mib']) for x in r) if r else -1
run=best=0
for x in r:
    run=run+1 if float(x['pages_in_s'] or 0)>1000 else 0; best=max(best,run)
print(int(mn), best)" "$OUT/k6-process.csv" 2>/dev/null || echo "? ?")
  echo "win_avail_min_mib=${memv% *} paging_run_samples=${memv#* }"
  { [ "${memv% *}" != "?" ] && [ "${memv% *}" -ge 1024 ] && [ "${memv#* }" -lt 5 ]; } || ok=0
  # WSL2 VM 메모리 부족: k6 가 VM 안에서 돌므로 VM 가용 메모리가 1GB 밑으로 내려가면 무효 (0-4, 7차)
  vmmin=$(python -c "import csv,sys; v=[float(r['vm_avail_mib']) for r in csv.DictReader(open(sys.argv[1],encoding='utf-8-sig')) if r.get('vm_avail_mib')]; print(int(min(v)) if v else -1)" "$OUT/k6-process.csv" 2>/dev/null || echo "?")
  echo "vm_avail_min_mib=$vmmin"
  { [ "$vmmin" != "?" ] && [ "$vmmin" -ge 1024 ]; } || ok=0
  # 기준선 실행에서 앱이 재시작했으면 무효. DEV 메모리 실행(추가 compose)의 재시작·OOM은 결과로 기록한다
  if [ -z "$EXTRA" ] && ! grep -q "restarts=0 " "$OUT/app-state.txt"; then echo "app_restarted_in_baseline"; ok=0; fi
  [ "$ok" = 1 ] && echo "VALID" || echo "INVALID"
} > "$OUT/validity.txt" 2>&1
# head 가 먼저 닫혀 grep 이 SIGPIPE 로 끝나면 pipefail 때문에 실행 전체가 실패 처리된다(T22)
grep -v '^time=' "$OUT/k6.txt" | head -20 || true
cat "$OUT/app-state.txt" "$OUT/validity.txt"
