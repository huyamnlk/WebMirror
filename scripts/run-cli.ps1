# Chạy giao diện dòng lệnh (CLI) của WebMirror (crawl, serve, verify, benchmark, --help)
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
    if ($args.Count -eq 0) {
        & java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -jar $JarPath --help
    } else {
        & java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -jar $JarPath @args
    }
} finally {
    Pop-Location
}
