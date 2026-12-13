# Cloudflare 优选 IP 订阅服务 - Windows 启动脚本（后台常驻）
# 用法：  powershell -ExecutionPolicy Bypass -File .\start.ps1
# 配置优先级（Python 解释器）：
#   $env:OPTSUB_PYTHON > .env 的 python_exe > 仓库内 .venv\Scripts\python.exe > PATH 上的 python
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$PidFile = Join-Path $PSScriptRoot 'optimal_ip\server.pid'
$LogFile = Join-Path $PSScriptRoot 'optimal_ip\server.log'
$ErrFile = Join-Path $PSScriptRoot 'optimal_ip\server.err.log'
$EnvFile = Join-Path $PSScriptRoot '.env'

function Read-EnvValue([string]$key) {
    if (-not (Test-Path -LiteralPath $EnvFile)) { return $null }
    $line = Get-Content -LiteralPath $EnvFile -Encoding UTF8 |
        Where-Object { $_ -match "^\s*$([regex]::Escape($key))\s*=" } | Select-Object -Last 1
    if (-not $line) { return $null }
    return ($line -split '=', 2)[1].Trim()
}

function Get-ServerProcess {
    if (-not (Test-Path -LiteralPath $PidFile)) { return $null }
    $procId = (Get-Content -LiteralPath $PidFile -Raw).Trim()
    if (-not $procId) { return $null }
    Get-Process -Id $procId -ErrorAction SilentlyContinue
}

function Show-Tail([string]$path, [int]$n = 10) {
    # 日志由服务持续追加写入：按「字节」读取并容错解码，避免读到半个多字节
    # 字符时抛异常（中文 UTF-8 被截断时会误判为启动失败）
    if (-not (Test-Path -LiteralPath $path)) { return }
    try {
        $fs = [System.IO.File]::Open($path, 'Open', 'Read', 'ReadWrite')
        try {
            $len = [int][Math]::Min($fs.Length, 20000)
            $null = $fs.Seek($fs.Length - $len, 'Begin')
            $buf = New-Object byte[] $len
            $null = $fs.Read($buf, 0, $len)
        } finally { $fs.Dispose() }
        $enc = New-Object System.Text.UTF8Encoding($false, $false)
        $text = $enc.GetString($buf)
        ($text -split "`r?`n" | Where-Object { $_ } | Select-Object -Last $n) | ForEach-Object { Write-Host $_ }
    } catch {
        Write-Host "(读取日志失败: $($_.Exception.Message))"
    }
}

if (-not (Test-Path -LiteralPath $EnvFile)) {
    Write-Host '错误: 缺少 .env 配置文件'
    Write-Host '请先执行: Copy-Item .env.example .env 并填入 sub_url'
    exit 1
}

New-Item -ItemType Directory -Force -Path (Join-Path $PSScriptRoot 'optimal_ip') | Out-Null

$Port = Read-EnvValue 'port'
if (-not $Port) { $Port = '9986' }

$existing = Get-ServerProcess
if ($existing) {
    Write-Host "服务已在运行 (PID $($existing.Id))"
    Write-Host "Clash Verge 订阅地址: http://127.0.0.1:$Port/sub"
    exit 0
}

# 等待端口释放（刚执行过 stop.ps1 时旧进程退出需要 1~2 秒）
for ($i = 0; $i -lt 20; $i++) {
    if (-not (Get-NetTCPConnection -LocalPort ([int]$Port) -State Listen -ErrorAction SilentlyContinue)) { break }
    Start-Sleep -Milliseconds 500
}
if (Get-NetTCPConnection -LocalPort ([int]$Port) -State Listen -ErrorAction SilentlyContinue) {
    $owner = (Get-NetTCPConnection -LocalPort ([int]$Port) -State Listen | Select-Object -First 1).OwningProcess
    Write-Host "错误: 端口 $Port 仍被占用（PID $owner）"
    Write-Host "可用 netstat -ano | findstr :$Port 查看占用进程"
    exit 1
}

# ---- 选择 Python 解释器（优先虚拟环境） ----
$Py = $env:OPTSUB_PYTHON
if (-not $Py) {
    $cfgPy = Read-EnvValue 'python_exe'
    if ($cfgPy) { $Py = $cfgPy }
}
if (-not $Py) {
    $venvPy = Join-Path $PSScriptRoot '.venv\Scripts\python.exe'
    if (Test-Path -LiteralPath $venvPy) { $Py = $venvPy }
}
if (-not $Py) {
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd) { $Py = $cmd.Source }
}
if (-not $Py -or -not (Test-Path -LiteralPath $Py)) {
    Write-Host '错误: 未找到 Python 解释器'
    Write-Host '可创建虚拟环境后在 .env 中设置 python_exe=...\Scripts\python.exe'
    exit 1
}

# 用 cmd 的重定向把服务完全脱离当前控制台（直接 Start-Process 重定向时，
# 调用方若继承管道会一直等不到返回）。
# 命令行侧只用基础路径、不加引号嵌套，避免不同 cmd 版本对长引号的解析差异。
function Quote([string]$s) { if ($s -match '\s') { '"' + $s + '"' } else { $s } }
$cmdLine = "/c " + (Quote $Py) + " -u " + (Quote (Join-Path $PSScriptRoot 'server.py')) + `
    " > " + (Quote $LogFile) + " 2> " + (Quote $ErrFile)
$proc = Start-Process -FilePath $env:ComSpec -ArgumentList $cmdLine `
    -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -PassThru
Set-Content -LiteralPath $PidFile -Value $proc.Id -NoNewline
Write-Host "已启动 (PID $($proc.Id)，解释器 $Py)"

# 等待服务真正就绪（最多 10 秒），并把真正监听端口的 python 进程写入 PID 文件。
# 注意：外层 cmd /c 的退出码不可靠（可能先于探活结束），一律以 /status 是否可访问为准
$url = "http://127.0.0.1:$Port/status"
for ($i = 0; $i -lt 50; $i++) {
    if ($i -gt 0) { Start-Sleep -Milliseconds 200 }
    try {
        $null = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 2
        $listener = Get-NetTCPConnection -LocalPort ([int]$Port) -State Listen -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($listener) { Set-Content -LiteralPath $PidFile -Value $listener.OwningProcess -NoNewline }
        Write-Host "服务已启动 (PID $(if ($listener) { $listener.OwningProcess } else { $proc.Id }))"
        Write-Host "在 Clash Verge 中使用订阅地址: http://127.0.0.1:$Port/sub"
        Write-Host "查看状态: http://127.0.0.1:$Port/status    日志: optimal_ip\server.log"
        exit 0
    } catch {
        if ($proc.HasExited -and -not (Get-NetTCPConnection -LocalPort ([int]$Port) -State Listen -ErrorAction SilentlyContinue)) {
            Write-Host "启动失败（退出码 $($proc.ExitCode)），最近日志:"
            Show-Tail $LogFile 10
            Show-Tail $ErrFile 10
            Remove-Item -LiteralPath $PidFile -ErrorAction SilentlyContinue
            exit 1
        }
    }
}

Write-Host '服务进程已运行但尚未就绪，最近日志:'
Show-Tail $LogFile 10
Show-Tail $ErrFile 10
