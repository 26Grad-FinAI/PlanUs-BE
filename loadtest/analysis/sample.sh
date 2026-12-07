#!/usr/bin/env bash
# 앱·DB 컨테이너의 CPU·메모리·스왑을 약 2초 간격으로 CSV에 남긴다 (#186).
#   loadtest/analysis/sample.sh <출력 CSV>   (끝낼 때는 프로세스를 종료)
# 열: epoch, container, cpu_pct(200 = 2코어 전부), mem_bytes(cgroup memory.current), swap_bytes(memory.swap.current)
# - docker stats 는 호출마다 수 초가 걸려 간격이 9초까지 벌어진다. cgroup 의 cpu.stat usage_usec 를 직접 읽어
#   직전 표본과의 차이로 CPU 사용률을 계산한다.
# - Git Bash 는 /sys/... 인자를 Windows 경로로 바꿔 버린다(T14). MSYS_NO_PATHCONV=1 로 막는다.
export MSYS_NO_PATHCONV=1
out="$1"
echo "epoch,container,cpu_pct,mem_bytes,swap_bytes" > "$out"
declare -A prev_u prev_t
while true; do
  for c in app db; do
    n="planus-loadtest-$c-1"
    read -r u m s < <(docker exec "$n" sh -c \
      'echo $(awk "/usage_usec/{print \$2}" /sys/fs/cgroup/cpu.stat) $(cat /sys/fs/cgroup/memory.current) $(cat /sys/fs/cgroup/memory.swap.current)' 2>/dev/null)
    now=$(date +%s%N)
    cpu=""
    if [ -n "$u" ] && [ -n "${prev_u[$c]:-}" ]; then
      cpu=$(awk -v du=$((u - prev_u[$c])) -v dt=$((now - prev_t[$c])) 'BEGIN { printf "%.1f", 100 * du * 1000 / dt }')
    fi
    prev_u[$c]="$u"; prev_t[$c]="$now"
    echo "$((now / 1000000000)),$c,$cpu,$m,$s" >> "$out"
  done
  sleep 1
done
