# Khởi chạy Java Swing GUI trên Máy B (Client) kết nối tới Máy A (Server) qua mạng LAN
# Cách dùng:
#   .\scripts\run-client-lan.ps1 192.168.1.10
#   .\scripts\run-client-lan.ps1 http://192.168.1.10:8000
#   .\scripts\run-client-lan.ps1   (sẽ hỏi nhập IP trực tiếp)
param(
    [string]$ServerTarget = ""
)

$ErrorActionPreference = "Stop"
try {
    chcp.com 65001 > $null
    [Console]::InputEncoding  = [System.Text.Encoding]::UTF8
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    $OutputEncoding           = [System.Text.Encoding]::UTF8
} catch {}

if ([string]::IsNullOrWhiteSpace($ServerTarget)) {
    $ServerTarget = Read-Host "Nhập địa chỉ IP LAN của Máy Server (ví dụ 192.168.1.10)"
}
$ServerTarget = $ServerTarget.Trim()
if ([string]::IsNullOrWhiteSpace($ServerTarget)) {
    Write-Host "Bạn chưa nhập địa chỉ IP Server." -ForegroundColor Red
    exit 1
}

if ($ServerTarget -match '^https?://') {
    $ApiUrl = $ServerTarget.TrimEnd('/')
} elseif ($ServerTarget -match ':\d+$') {
    $ApiUrl = "http://$ServerTarget"
} else {
    $ApiUrl = "http://${ServerTarget}:8000"
}

Write-Host "Đang kiểm tra kết nối tới Server tại $ApiUrl/api/health ..." -ForegroundColor Cyan
try {
    $resp = Invoke-RestMethod -Uri "$ApiUrl/api/health" -TimeoutSec 4
    Write-Host "Kết nối thành công! Server version: $($resp.version)" -ForegroundColor Green
} catch {
    Write-Host "Cảnh báo: Chưa ping được $ApiUrl/api/health ($($_.Exception.Message))." -ForegroundColor Yellow
    Write-Host "Hãy kiểm tra: (1) 2 máy cùng Wi-Fi/LAN, (2) Máy A đã chạy run-server-lan.ps1, (3) Máy A đã mở Firewall." -ForegroundColor Yellow
}

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$JarPath = Join-Path $ProjectRoot "target\webmirror-2.0.0.jar"
Push-Location -LiteralPath $ProjectRoot
try {
    if (-not (Test-Path -LiteralPath $JarPath)) {
        Write-Host "Chưa có tệp JAR, đang đóng gói bằng Maven Wrapper..." -ForegroundColor Yellow
        & (Join-Path $ProjectRoot "mvnw.cmd") -DskipTests package
    }
    & java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -jar $JarPath gui --api-url $ApiUrl
} finally {
    Pop-Location
}
