# 측정 PC의 전원 상태 확인과 측정 구간 검사 (#186).
#   powershell -NoProfile -File loadtest/analysis/power.ps1 -Mode pre
#   powershell -NoProfile -File loadtest/analysis/power.ps1 -Mode post -Start <epoch> -End <epoch>
# pre : 전원 연결 여부·배터리·전원 구성표·전원 모드 출력. 전원이 연결돼 있지 않으면 종료 코드 1
# post: 구간 안에 절전(Modern Standby) 진입이나 전원 분리가 있었는지 출력. 있으면 종료 코드 1
# 근거: 노트북 H 시리즈 CPU는 배터리에서 전력 한도가 낮아지고, 덮개를 닫으면 절전에 들어가 측정이 멈춘다(T18).
param([string]$Mode, [long]$Start = 0, [long]$End = 0)
if ($Mode -eq "pre") {
  $online = (Get-CimInstance -Namespace root/wmi -ClassName BatteryStatus -ErrorAction SilentlyContinue | Select-Object -First 1).PowerOnline
  $b = Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue
  $scheme = (powercfg /getactivescheme) -join " "
  $reg = Get-ItemProperty 'HKLM:\SYSTEM\CurrentControlSet\Control\Power\User\PowerSchemes' -ErrorAction SilentlyContinue
  "ac_online=$online"
  "battery_pct=$($b.EstimatedChargeRemaining)"
  "power_scheme=$scheme"
  "power_mode_overlay_ac=$($reg.ActiveOverlayAcPowerScheme)"
  if ($b -and -not $online) { exit 1 }
  exit 0
}
if ($Mode -eq "post") {
  $s = [DateTimeOffset]::FromUnixTimeSeconds($Start).LocalDateTime
  $e = [DateTimeOffset]::FromUnixTimeSeconds($End).LocalDateTime
  $ev = @(Get-WinEvent -FilterHashtable @{LogName='System'; ProviderName='Microsoft-Windows-Kernel-Power'; Id=105,506; StartTime=$s; EndTime=$e} -ErrorAction SilentlyContinue)
  $bad = 0
  foreach ($x in $ev) {
    if ($x.Id -eq 506) { "standby_entered=$($x.TimeCreated)"; $bad++ }
    if ($x.Id -eq 105) {
      $ac = ([xml]$x.ToXml()).Event.EventData.Data | Where-Object { $_.Name -eq 'AcOnline' }
      if ($ac.'#text' -eq 'false') { "ac_lost=$($x.TimeCreated)"; $bad++ }
    }
  }
  if ($bad -gt 0) { exit 1 }
  "power_events=none"
  exit 0
}
