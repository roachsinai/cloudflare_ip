# Cloudflare 优选 IP 订阅服务 - Windows 停止脚本
# 用法：  powershell -ExecutionPolicy Bypass -File .\stop.ps1
# 说明：start.ps1 记录的 PID 是外层 cmd.exe；服务实际由它拉起的 python 进程监听端口。
#       这里先按 PID 树清理，再按端口兜底，确保服务与 cfst 子进程都被结束。
param([int]$Port = 0)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$PidFile = Join-Path $PSScriptRoot 'optimal_ip\server.pid'
$EnvFile = Join-Path $PSScriptRoot '.env'

function Stop-Tree([int]$procId) {
    $children = Get-CimInstance Win32_Process -Filter "ParentProcessId=$procId" -ErrorAction SilentlyContinue
    foreach ($child in $children) { Stop-Tree -procId $child.ProcessId }
    if (Get-Process -Id $procId -ErrorAction SilentlyContinue) {
        Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
    }
}

if ($Port -le 0 -and (Test-Path -LiteralPath $EnvFile)) {
    $line = Get-Content -LiteralPath $EnvFile -Encoding UTF8 |
        Where-Object { $_ -match '^\s*port\s*=' } | Select-Object -Last 1
    if ($line) { $Port = [int](($line -split '=', 2)[1].Trim()) }
}
if ($Port -le 0) { $Port = 9986 }

$stopped = @()

# 1) PID 文件记录的进程树
if (Test-Path -LiteralPath $PidFile) {
    $rootPid = (Get-Content -LiteralPath $PidFile -Raw).Trim()
    if ($rootPid -and (Get-Process -Id $rootPid -ErrorAction SilentlyContinue)) {
        Stop-Tree -procId ([int]$rootPid)
        $stopped += $rootPid
    }
}

# 2) 兜底：仍在监听端口、或命令行是本仓库 server.py 的进程（含 cfst 子进程）
for ($i = 0; $i -lt 10; $i++) {
    $listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    $serverProcs = Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" |
        Where-Object { $_.CommandLine -and ($_.CommandLine -like "*$PSScriptRoot\server.py*" -or $_.CommandLine -like '*server.py*') }
    $targets = @()
    if ($listener) { $targets += $listener.OwningProcess }
    if ($serverProcs) { $targets += $serverProcs.ProcessId }
    if (-not $targets) { break }
    foreach ($target in ($targets | Sort-Object -Unique)) {
        if ($stopped -notcontains "$target") { $stopped += "$target" }
        Stop-Tree -procId $target
    }
    Start-Sleep -Milliseconds 500
}

# 3) 本仓库残留的 cfst 子进程
Get-Process cfst -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.Id -Force -ErrorAction SilentlyContinue
    $stopped += $_.Id
}
Remove-Item -LiteralPath $PidFile -ErrorAction SilentlyContinue

if ($stopped.Count -gt 0) {
    Write-Host "已停止服务 (相关进程: $($stopped -join ', '))"
} else {
    Write-Host '服务并未在运行'
}
