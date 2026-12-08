#!/usr/bin/env bash
# 앱·DB 컨테이너의 CPU·메모리·스왑·스로틀링·메모리 압력을 약 3초 간격으로 CSV에 남긴다 (#186).
#   loadtest/analysis/sample.sh <출력 CSV>   (끝낼 때는 프로세스를 종료)
# 열:
#   cpu_pct        200 = 2코어 전부 (cpu.stat usage_usec 의 직전 표본 대비 증가)
#   mem_bytes      memory.current. 회수 가능한 페이지 캐시가 들어가 실제 사용보다 클 수 있다(참고용)
#   swap_bytes     memory.swap.current
#   anon_bytes     memory.stat anon. 프로세스가 실제로 쓰는 메모리(힙·스택 등)
#   throttled_pct  직전 표본 이후 CFS 쿼터 때문에 멈춰 있던 시간의 비율(throttled_usec 증가 ÷ 경과 시간)
#   nr_throttled   직전 표본 이후 스로틀된 100ms 주기 수
#   psi_some10     memory.pressure 'some avg10'. 메모리를 기다리느라 멈춘 시간 비율(%, 최근 10초 평균). 메모리 포화 판정
#   pgmajfault     직전 표본 이후 major fault 수(스왑·디스크에서 다시 읽어 들인 페이지)
# cpu.stat·memory.stat 의 카운터는 컨테이너가 뜬 뒤의 누적값이라, 모두 직전 표본과의 차이로 기록한다.
# - cpus: 2 는 사용 시간 한도라, 스레드가 많은 JVM이 100ms 주기의 몫을 앞에서 다 쓰면 나머지 동안 멈춘다.
#   EC2에는 없는 인공 지연이라 따로 기록한다.
# - docker stats 는 호출마다 수 초가 걸려 cgroup 을 직접 읽는다(T17). Git Bash 경로 변환은 막는다(T14).
export MSYS_NO_PATHCONV=1
out="$1"
echo "epoch,container,cpu_pct,mem_bytes,swap_bytes,anon_bytes,throttled_pct,nr_throttled,psi_some10,pgmajfault" > "$out"
read -r -d '' PROBE <<'SH'
f=/sys/fs/cgroup
awk '/^usage_usec/{u=$2} /^throttled_usec/{t=$2} /^nr_throttled/{n=$2} END{printf "%s %s %s ", u, t, n}' $f/cpu.stat
printf "%s %s " "$(cat $f/memory.current)" "$(cat $f/memory.swap.current)"
awk '/^anon /{a=$2} /^pgmajfault /{m=$2} END{printf "%s %s ", a, m}' $f/memory.stat
awk '/^some/{split($2, x, "="); print x[2]}' $f/memory.pressure
SH
declare -A pu pt pthr pnr pmf
while true; do
  for c in app db; do
    read -r u thr nr m s a mf psi < <(docker exec "planus-loadtest-$c-1" sh -c "$PROBE" 2>/dev/null)
    now=$(date +%s%N)
    cpu=""; tp=""; dn=""; dmf=""
    if [ -n "$u" ] && [ -n "${pu[$c]:-}" ]; then
      dt=$((now - pt[$c]))
      cpu=$(awk -v d=$((u - pu[$c])) -v t=$dt 'BEGIN { printf "%.1f", 100 * d * 1000 / t }')
      tp=$(awk -v d=$((thr - pthr[$c])) -v t=$dt 'BEGIN { printf "%.1f", 100 * d * 1000 / t }')
      dn=$((nr - pnr[$c])); dmf=$((mf - pmf[$c]))
    fi
    pu[$c]="$u"; pt[$c]="$now"; pthr[$c]="$thr"; pnr[$c]="$nr"; pmf[$c]="$mf"
    echo "$((now / 1000000000)),$c,$cpu,$m,$s,$a,$tp,$dn,$psi,$dmf" >> "$out"
  done
  sleep 1
done
