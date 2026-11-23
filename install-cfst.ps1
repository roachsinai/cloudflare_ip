# 下载当前平台对应的 cfst（XIU2/CloudflareSpeedTest）二进制到 cfst/ 目录
# 用法：  powershell -ExecutionPolicy Bypass -File .\install-cfst.ps1 [-Version v2.3.5] [-Proxy http://127.0.0.1:7890]
param(
    [string]$Version = 'v2.3.5',
    [string]$Proxy = $env:HTTPS_PROXY
)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$Arch = 'amd64'
if ($env:PROCESSOR_ARCHITECTURE -eq 'ARM64') {
    $Arch = 'arm64'
} elseif ($env:PROCESSOR_ARCHITECTURE -eq 'x86' -and -not $env:PROCESSOR_ARCHITEW6432) {
    $Arch = '386'
} elseif ($env:PROCESSOR_ARCHITECTURE -notin @('AMD64', 'x86')) {
    Write-Host "错误: 不支持的架构 $($env:PROCESSOR_ARCHITECTURE)"
    exit 1
}

$Name = "cfst_windows_$Arch"
$Base = "https://github.com/XIU2/CloudflareSpeedTest/releases/download/$Version"
$Zip = "cfst\$Name.zip"
$Dest = "cfst\$Name"

New-Item -ItemType Directory -Force -Path 'cfst' | Out-Null
Write-Host "下载 $Name ($Version) ..."
if ($Proxy) {
    Write-Host "使用代理: $Proxy"
    $curlArgs = @('-fsSL', '--retry', '5', '--retry-all-errors', '--retry-delay', '2', '-C', '-', '--proxy', $Proxy, '-o', $Zip, "$Base/$Name.zip")
} else {
    $curlArgs = @('-fsSL', '--retry', '5', '--retry-all-errors', '--retry-delay', '2', '-C', '-', '-o', $Zip, "$Base/$Name.zip")
}
for ($i = 1; $i -le 5; $i++) {
    try {
        & curl.exe @curlArgs
        if ($LASTEXITCODE -eq 0) { break }
    } catch { }
    Write-Host "重试 ($i/5) ..."
    Start-Sleep -Seconds 2
}

if (-not (Test-Path -LiteralPath $Zip)) { Write-Host '下载失败'; exit 1 }

Expand-Archive -LiteralPath $Zip -DestinationPath $Dest -Force
Remove-Item -LiteralPath $Zip -ErrorAction SilentlyContinue

$Exe = Join-Path $Dest 'cfst.exe'
if (-not (Test-Path -LiteralPath $Exe)) { Write-Host "错误: 解压后未找到 $Exe"; exit 1 }
Write-Host "完成: $Exe"
& $Exe -h 2>&1 | Select-Object -First 2
