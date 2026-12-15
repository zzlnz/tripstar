#requires -Version 5.1
<# 停止织途 TripStar 的前后端进程（8081 / 5174） #>
foreach ($port in 8081, 5174) {
  $pids = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue |
          Select-Object -ExpandProperty OwningProcess -Unique
  foreach ($p in $pids) {
    if ($p) { Stop-Process -Id $p -Force -ErrorAction SilentlyContinue }
  }
}
Write-Host '已停止 8081 / 5174 上的服务。' -ForegroundColor Green
