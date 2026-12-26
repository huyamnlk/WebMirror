# Khởi chạy WebMirror API + SSE Server cho mạng LAN (0.0.0.0:8000) trên Máy A (Server)
$ErrorActionPreference = "Stop"
try {
    chcp.com 65001 > $null
    [Console]::InputEncoding  = [System.Text.Encoding]::UTF8
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    $OutputEncoding           = [System.Text.Encoding]::UTF8
} catch {}

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$JarPath = Join-Path $ProjectRoot "target\webmirror-2.0.0.jar"
Push-Location -LiteralPath $ProjectRoot
try {
    if (-not (Test-Path -LiteralPath $JarPath)) {
        Write-Host "Chưa có tệp JAR, đang đóng gói bằng Maven Wrapper..." -ForegroundColor Yellow
        & (Join-Path $ProjectRoot "mvnw.cmd") -DskipTests package
    }
    Write-Host "=================================================================" -ForegroundColor Cyan
    Write-Host "  WEBMIRROR SERVER — CHẾ ĐỘ MẠNG LAN (0.0.0.0:8000)" -ForegroundColor Cyan
    Write-Host "  Lưu ý: Nếu Máy B không kết nối được, chạy scripts\open-firewall-lan.ps1" -ForegroundColor Yellow
    Write-Host "=================================================================" -ForegroundColor Cyan
    & java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -jar $JarPath api --host 0.0.0.0 --port 8000 @args
} finally {
    Pop-Location
}
