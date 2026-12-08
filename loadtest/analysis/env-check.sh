#!/usr/bin/env bash
# 측정 전 환경 확인 (#186, 0-2). run.sh 가 실행마다 부르고 결과를 <실행>/env-pre.txt 에 남긴다.
#   bash loadtest/analysis/env-check.sh <compose 명령> <출력 파일>
# 기준선과 개선 후의 환경이 같았다는 증거이자, 사람의 기억에 맡기던 조건을 검사로 바꾼 것이다(T18).
# 하나라도 어기면 종료 코드 1 → run.sh 가 측정하지 않는다.
#  1) WSL2 VM: .wslconfig(memory=16GB, swap=4GB)가 적용됐는가 — MemTotal 15~17GiB, SwapTotal 4GiB
#  2) Windows 메모리: 가용 − (16GiB − 현재 vmmem) ≥ 2GiB (VM이 상한까지 커져도 Windows에 여유가 남는가. k6는 VM 안에서 돈다)
#  3) Windows Update 일시 중지(배치 중간에 설치·재시작이 끼어들지 않게)
#  4) Prometheus 가 앱 관리 포트(app:9091)를 수집 중인가 (T19)
#  5) 앱 컨테이너 cgroup 한도와 JVM 힙 상한 (기록만. DEV 메모리 실행이면 526MiB / 스왑 2GiB 여야 한다)
export MSYS_NO_PATHCONV=1
C="$1"; OUT="$2"
ok=1
{
  echo "== WSL2 VM (컨테이너에서 본 /proc/meminfo)"
  mt=$($C exec -T db awk '/^MemTotal/{print int($2/1024)}' /proc/meminfo | tr -d '\r')
  st=$($C exec -T db awk '/^SwapTotal/{print int($2/1024)}' /proc/meminfo | tr -d '\r')
  echo "vm_mem_mib=$mt vm_swap_mib=$st docker_mem_bytes=$(docker info --format '{{.MemTotal}}')"
  if [ "${mt:-0}" -lt 15000 ] || [ "${mt:-0}" -gt 17000 ] || [ "${st:-0}" -ne 4096 ]; then echo "FAIL .wslconfig(memory=16GB, swap=4GB)가 적용되지 않음"; ok=0; fi

  echo "== Windows 메모리"
  read -r avail vmmem < <(powershell -NoProfile -Command "\$m=Get-CimInstance Win32_PerfFormattedData_PerfOS_Memory; \$v=(Get-Process vmmem* -ErrorAction SilentlyContinue | Measure-Object WorkingSet64 -Sum).Sum/1MB; '{0} {1}' -f \$m.AvailableMBytes, [math]::Round(\$v)" | tr -d '\r')
  head=$((avail - (16384 - vmmem)))
  echo "win_avail_mib=$avail vmmem_mib=$vmmem headroom_mib=$head need_mib=2048"
  if [ "$head" -lt 2048 ]; then echo "FAIL 메모리 여유 부족: 다른 앱을 닫는다"; ok=0; fi

  echo "== Windows Update"
  # 일시 중지를 눌렀어도 이미 받아 둔 업데이트는 재시작할 수 있다(T24). 재시작 대기 중이면 측정하지 않고, OS 빌드를 남긴다
  osinfo=$(powershell -NoProfile -Command "\$v=Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion'; \$p=(Test-Path 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\WindowsUpdate\Auto Update\RebootRequired') -or (Test-Path 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Component Based Servicing\RebootPending'); 'os_build={0}.{1} reboot_pending={2}' -f \$v.CurrentBuild, \$v.UBR, \$p" | tr -d '')
  echo "$osinfo kernel=$($C exec -T db uname -r | tr -d '')"
  echo "$osinfo" | grep -q 'reboot_pending=False' || { echo "FAIL Windows 가 재시작 대기 중 (재시작한 뒤 측정)"; ok=0; }
  # Windows 11 26200 은 일시 중지 만료 시각(PauseUpdatesExpiryTime)을 남기지 않는다(T20).
  # 그래서 원본 값을 기록하고, 만료 시각이 없으면 사람이 화면에서 확인한 기록(12시간 이내)을 요구한다.
  reg=$(powershell -NoProfile -Command "\$p=(Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\WindowsUpdate\UX\Settings' -ErrorAction SilentlyContinue).PauseUpdatesExpiryTime; \$u=Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\WindowsUpdate\UpdatePolicy\Settings' -ErrorAction SilentlyContinue; 'expiry={0} PausedQualityStatus={1} PausedQualityDate_utc={2}' -f \$p, \$u.PausedQualityStatus, \$u.PausedQualityDate" | tr -d '\r')
  echo "$reg"
  conf=loadtest/results/update-pause-confirmed.txt
  if echo "$reg" | grep -q '^expiry= ' ; then
    if [ -f "$conf" ] && [ $(( $(date +%s) - $(stat -c %Y "$conf") )) -lt 43200 ]; then echo "user_confirmed: $(cat "$conf")"
    else echo "FAIL Windows Update 일시 중지를 확인할 수 없음 (화면에서 확인 후 $conf 에 기록)"; ok=0; fi
  fi

  echo "== Prometheus 수집 대상"
  tg=$(curl -s http://127.0.0.1:9090/api/v1/targets | python -c "import json,sys; print(' '.join(t['scrapeUrl']+'='+t['health'] for t in json.load(sys.stdin)['data']['activeTargets']))")
  echo "$tg"
  echo "$tg" | grep -q "app:9091/actuator/prometheus=up" || { echo "FAIL Prometheus 가 app:9091 을 수집하지 않음 (설정을 바꿨으면 prometheus 재시작, T19)"; ok=0; }

  echo "== 앱 컨테이너 한도·JVM"
  echo "memory.max=$(docker exec planus-loadtest-app-1 cat /sys/fs/cgroup/memory.max) memory.swap.max=$(docker exec planus-loadtest-app-1 cat /sys/fs/cgroup/memory.swap.max) cpu.max=$(docker exec planus-loadtest-app-1 cat /sys/fs/cgroup/cpu.max)"
  curl -s http://127.0.0.1:19091/actuator/prometheus | awk '/^jvm_memory_max_bytes\{.*area="heap"/{if ($NF>0) s+=$NF} /^jvm_gc_pause_seconds_count/{split($0,a,"gc=\""); split(a[2],b,"\""); g[b[1]]=1} END{printf "jvm_heap_max_mib=%d gc=", s/1048576; for (k in g) printf "%s;", k; print ""}'
  [ "$ok" = 1 ] && echo "ENV OK" || echo "ENV FAIL"
} > "$OUT" 2>&1
cat "$OUT"
[ "$ok" = 1 ]
