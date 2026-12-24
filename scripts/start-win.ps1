#requires -Version 5.1
<#
  织途 TripStar - Windows 一键启动脚本（由 Mac 版 start-mac.sh 改写）
  依赖：JDK 21、MySQL 8.4（通过根目录 .env 或环境变量配置 DB_USERNAME / DB_PASSWORD）、Redis、Node.js 22+
  用法：右键“使用 PowerShell 运行”，或在项目根目录执行 .\scripts\start-win.ps1
#>
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}

$ROOT = Split-Path -Parent $PSScriptRoot
$JAVA_DIR = Join-Path $ROOT 'TripStar-Java'
$WEB_DIR  = Join-Path $ROOT 'TripStar-Web'
$LOG_DIR  = Join-Path $ROOT 'logs'
if (-not (Test-Path $LOG_DIR)) { New-Item -ItemType Directory -Path $LOG_DIR | Out-Null }
$JAR      = Join-Path $JAVA_DIR 'app\target\app-0.0.1-SNAPSHOT.jar'
$MYSQL    = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe'

# 自动加载本地 .env（已加入 .gitignore，不会提交到 Git）
foreach ($envFile in @(Join-Path $ROOT '.env'), @(Join-Path $JAVA_DIR '.env')) {
  if (Test-Path $envFile) {
    Get-Content $envFile | ForEach-Object {
      $line = $_.Trim()
      if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
        $kv = $line.Split('=', 2)
        [Environment]::SetEnvironmentVariable($kv[0].Trim(), $kv[1].Trim(), 'Process')
      }
    }
  }
}

$DB_USER  = if ($env:DB_USERNAME) { $env:DB_USERNAME } else { 'root' }
$DB_PASS  = if ($env:DB_PASSWORD) { $env:DB_PASSWORD } else { '' }

function Write-Step($msg) { Write-Host "=== $msg ===" -ForegroundColor Cyan }
function Write-Ok($msg)   { Write-Host "[OK] $msg" -ForegroundColor Green }
function Write-Warn2($msg){ Write-Host "[WARN] $msg" -ForegroundColor Yellow }

# ---------- 1. 定位 JDK 21 ----------
Write-Step '1. 检查 JDK 21'
$jdk = $null
$candidates = @()
if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
$candidates += (Get-ChildItem "$env:USERPROFILE\java" -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | ForEach-Object FullName)
$candidates += (Get-ChildItem 'C:\Program Files\Java','C:\Program Files\Microsoft','C:\Program Files\Eclipse Adoptium' -Directory -Filter '*21*' -ErrorAction SilentlyContinue | ForEach-Object FullName)
foreach ($c in $candidates) {
  $exe = Join-Path $c 'bin\java.exe'
  if (Test-Path $exe) {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'   # java -version 走 stderr，Stop 模式会误判为异常
    $ver = (& $exe -version 2>&1 | Out-String)
    $ErrorActionPreference = $prevEap
    if ($ver -match '"21\.') { $jdk = $c; break }
  }
}
if (-not $jdk) { throw '未找到 JDK 21，请先安装并配置 JAVA_HOME 环境变量' }
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
Write-Ok "JDK 21：$jdk"

# ---------- 2. 检查 MySQL / Redis ----------
Write-Step '2. 检查 MySQL 与 Redis 服务'
foreach ($svc in 'MySQL84','Redis') {
  $s = Get-Service -Name $svc -ErrorAction SilentlyContinue
  if ($s -and $s.Status -ne 'Running') {
    Write-Warn2 "$svc 未运行，尝试启动…"
    Start-Service $svc -ErrorAction SilentlyContinue
  }
}
$env:MYSQL_PWD = $DB_PASS
& $MYSQL -u $DB_USER -e 'SELECT 1;' > $null 2>&1
if ($LASTEXITCODE -ne 0) { throw "无法连接 MySQL，请确认 MySQL 8.4 已启动，并在根目录 .env 或环境变量中正确配置 DB_USERNAME / DB_PASSWORD" }
& $MYSQL -u $DB_USER -e 'CREATE DATABASE IF NOT EXISTS tripstar DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;' 2>&1 | Out-Null
Write-Ok "MySQL 3306（tripstar 库已就绪，表结构与种子数据由后端启动时自动初始化）"

if (Test-Path 'C:\Program Files\Redis\redis-cli.exe') {
  $pong = & 'C:\Program Files\Redis\redis-cli.exe' ping 2>&1
  if ($pong -match 'PONG') { Write-Ok 'Redis 6379 运行中' }
  else { Write-Warn2 'Redis 未响应，POI 缓存与幂等锁会自动降级，不影响启动' }
} else {
  Write-Warn2 '未检测到 redis-cli，跳过 Redis 检查'
}

# ---------- 3. 清理旧端口 ----------
Write-Step '3. 停止旧进程（8081 / 5174）'
foreach ($port in 8081, 5174) {
  $pids = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue |
          Select-Object -ExpandProperty OwningProcess -Unique
  foreach ($p in $pids) { if ($p) { Stop-Process -Id $p -Force -ErrorAction SilentlyContinue } }
}
Write-Ok '端口已清理'

# ---------- 4. 启动后端 ----------
Write-Step '4. 启动 Spring Boot 后端（8081）'
if (-not (Test-Path $JAR)) {
  Write-Warn2 '未发现后端 Jar，正在执行 Maven 打包…'
  Push-Location $JAVA_DIR
  & mvn.cmd -DskipTests package
  Pop-Location
  if (-not (Test-Path $JAR)) { throw 'Maven 打包失败，未生成 Jar' }
}
$outLog = Join-Path $LOG_DIR 'backend-win.out.log'
$errLog = Join-Path $LOG_DIR 'backend-win.err.log'
Start-Process -FilePath (Join-Path $jdk 'bin\java.exe') `
  -ArgumentList '-Dfile.encoding=UTF-8','-jar',$JAR,'--spring.profiles.active=dev','--server.port=8081' `
  -WorkingDirectory $JAVA_DIR -RedirectStandardOutput $outLog -RedirectStandardError $errLog | Out-Null

Write-Host '等待后端健康检查通过…'
$ready = $false
for ($i = 0; $i -lt 60; $i++) {
  Start-Sleep -Seconds 1
  try {
    $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8081/health' -TimeoutSec 2 -UseBasicParsing
    if ($r.StatusCode -eq 200) { $ready = $true; break }
  } catch {}
}
if (-not $ready) { throw "后端启动失败，请查看 $outLog 与 $errLog" }
Write-Ok '后端已就绪：http://127.0.0.1:8081'

# ---------- 5. 启动前端 ----------
Write-Step '5. 启动 React 前端（5174）'
if (-not (Test-Path (Join-Path $WEB_DIR 'node_modules\@esbuild\win32-x64'))) {
  Write-Warn2 '前端依赖缺失或不匹配（Mac 版二进制），正在重新安装…'
  Push-Location $WEB_DIR
  & npm.cmd ci --no-audit --no-fund
  Pop-Location
}
Start-Process -FilePath 'npm.cmd' -ArgumentList 'run','dev','--','--host','127.0.0.1','--port','5174' `
  -WorkingDirectory $WEB_DIR `
  -RedirectStandardOutput (Join-Path $LOG_DIR 'frontend-win.out.log') `
  -RedirectStandardError  (Join-Path $LOG_DIR 'frontend-win.err.log') | Out-Null

$up = $false
for ($i = 0; $i -lt 40; $i++) {
  Start-Sleep -Seconds 1
  if (Get-NetTCPConnection -State Listen -LocalPort 5174 -ErrorAction SilentlyContinue) { $up = $true; break }
}
if (-not $up) { throw "前端启动失败，请查看 $(Join-Path $LOG_DIR 'frontend-win.err.log')" }
Write-Ok '前端已就绪：http://127.0.0.1:5174'

Start-Process 'http://127.0.0.1:5174/'

Write-Host ''
Write-Host '==============================================' -ForegroundColor Magenta
Write-Host ' 织途 · 智能行程规划 答辩环境启动完成！' -ForegroundColor Magenta
Write-Host ' 前端访问地址：http://127.0.0.1:5174' -ForegroundColor Magenta
Write-Host ' 后端接口地址：http://127.0.0.1:8081' -ForegroundColor Magenta
Write-Host ' 演示游客账号：demo / 123456' -ForegroundColor Magenta
Write-Host ' 管理员账号  ：admin / admin123' -ForegroundColor Magenta
Write-Host ' 停止服务：关闭对应 java.exe 与 node.exe，或运行 .\scripts\stop-win.ps1' -ForegroundColor DarkGray
Write-Host '==============================================' -ForegroundColor Magenta
