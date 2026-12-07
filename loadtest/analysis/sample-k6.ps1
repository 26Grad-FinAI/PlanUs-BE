# k6 프로세스의 CPU·메모리를 약 2초 간격으로 CSV에 남긴다 (#186). 부하 발생기가 막혔는지 확인하는 용도.
#   powershell -NoProfile -File loadtest/analysis/sample-k6.ps1 -Out <CSV>
# 열: epoch, k6_cpu_pct(100 = 논리 코어 1개), k6_ws_mib(작업 집합), k6_procs,
#     cpu_perf_pct(PC 전체 CPU의 성능 비율, 100 = 정격 클럭. 발열로 클럭이 내려가면 줄어든다), cpu_mhz(정격),
#     win_avail_mib(Windows 가용 메모리), pages_in_s(디스크에서 읽어 들인 페이지/초 = 하드 폴트. 메모리가 모자라면 오른다)
# 메모리가 모자랄 때 k6는 CPU가 아니라 페이징으로 느려지므로 CPU 조건만으로는 잡히지 않는다(0-4).
# k6가 한 번 보인 뒤 사라지면(측정 종료) 스스로 끝난다. chocolatey 심(shim)과 실제 k6.exe 둘을 합산한다.
param([string]$Out)
[IO.File]::WriteAllText($Out, "epoch,k6_cpu_pct,k6_ws_mib,k6_procs,cpu_perf_pct,cpu_mhz,win_avail_mib,pages_in_s`n")
$seen = $false; $gone = 0; $prevCpu = $null; $prevT = $null
$deadline = (Get-Date).AddHours(2)
while ((Get-Date) -lt $deadline) {
  $ps = @(Get-Process k6 -ErrorAction SilentlyContinue)
  $now = Get-Date
  if ($ps.Count -gt 0) {
    $seen = $true; $gone = 0
    $cpuSec = ($ps | ForEach-Object { $_.TotalProcessorTime.TotalSeconds } | Measure-Object -Sum).Sum
    $ws = ($ps | Measure-Object -Property WorkingSet64 -Sum).Sum / 1MB
    $pct = ""
    if ($null -ne $prevCpu) { $pct = "{0:F1}" -f (100 * ($cpuSec - $prevCpu) / ($now - $prevT).TotalSeconds) }
    $prevCpu = $cpuSec; $prevT = $now
    $epoch = [DateTimeOffset]::new($now).ToUnixTimeSeconds()
    # 한국어 Windows에서도 되도록 성능 카운터 이름 대신 CIM 클래스로 읽는다
    $pi = Get-CimInstance Win32_PerfFormattedData_Counters_ProcessorInformation -Filter "Name='_Total'"
    $mem = Get-CimInstance Win32_PerfFormattedData_PerfOS_Memory
    [IO.File]::AppendAllText($Out, ("{0},{1},{2:F0},{3},{4},{5},{6},{7}`n" -f $epoch, $pct, $ws, $ps.Count, $pi.PercentProcessorPerformance, $pi.ProcessorFrequency, $mem.AvailableMBytes, $mem.PagesInputPersec))
  } elseif ($seen) {
    $gone++
    if ($gone -ge 3) { break }
  }
  Start-Sleep -Seconds 2
}
