# k6 컨테이너의 CPU·메모리와 PC·WSL2 VM 상태를 약 2초 간격으로 CSV에 남긴다 (#186). 부하 발생기가 막혔는지 확인하는 용도.
#   powershell -NoProfile -File loadtest/analysis/sample-k6.ps1 -Out <CSV>
# 열: epoch, k6_cpu_pct(100 = 논리 코어 1개), k6_ws_mib(익명 메모리), k6_procs(컨테이너 수),
#     cpu_perf_pct(PC 전체 CPU의 성능 비율, 100 = 정격 클럭. 발열로 클럭이 내려가면 줄어든다), cpu_mhz(정격),
#     win_avail_mib(Windows 가용 메모리), pages_in_s(디스크에서 읽어 들인 페이지/초 = 하드 폴트),
#     vm_avail_mib(WSL2 VM 의 MemAvailable. k6 가 VM 안에서 돌므로 여기가 모자라면 앱·DB 도 영향을 받는다)
# k6 컨테이너가 한 번 보인 뒤 사라지면(측정 종료) 스스로 끝난다.
param([string]$Out)
[IO.File]::WriteAllText($Out, "epoch,k6_cpu_pct,k6_ws_mib,k6_procs,cpu_perf_pct,cpu_mhz,win_avail_mib,pages_in_s,vm_avail_mib`n")
$probe = 'grep ^usage_usec /sys/fs/cgroup/cpu.stat; grep ''^anon '' /sys/fs/cgroup/memory.stat; grep ^MemAvailable /proc/meminfo'
$seen = $false; $gone = 0; $prevCpu = $null; $prevT = $null
$deadline = (Get-Date).AddHours(2)
while ((Get-Date) -lt $deadline) {
  $r = @(docker exec planus-loadtest-k6 sh -c $probe 2>$null)
  $now = Get-Date
  if ($r.Count -eq 3) {
    $seen = $true; $gone = 0
    $cpuSec = [double](($r[0] -split '\s+')[1]) / 1e6
    $ws = [double](($r[1] -split '\s+')[1]) / 1MB
    $vm = [math]::Round([double](($r[2] -split '\s+')[1]) / 1024)
    $pct = ""
    if ($null -ne $prevCpu) { $pct = "{0:F1}" -f (100 * ($cpuSec - $prevCpu) / ($now - $prevT).TotalSeconds) }
    $prevCpu = $cpuSec; $prevT = $now
    $epoch = [DateTimeOffset]::new($now).ToUnixTimeSeconds()
    # 한국어 Windows에서도 되도록 성능 카운터 이름 대신 CIM 클래스로 읽는다
    $pi = Get-CimInstance Win32_PerfFormattedData_Counters_ProcessorInformation -Filter "Name='_Total'"
    $mem = Get-CimInstance Win32_PerfFormattedData_PerfOS_Memory
    [IO.File]::AppendAllText($Out, ("{0},{1},{2:F0},1,{3},{4},{5},{6},{7}`n" -f $epoch, $pct, $ws, $pi.PercentProcessorPerformance, $pi.ProcessorFrequency, $mem.AvailableMBytes, $mem.PagesInputPersec, $vm))
  } elseif ($seen) {
    $gone++
    if ($gone -ge 3) { break }
  }
  Start-Sleep -Seconds 2
}
