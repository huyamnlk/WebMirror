# Biên dịch và đóng gói runnable JAR cho WebMirror (Java 21)
$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $ProjectRoot
try {
    & (Join-Path $ProjectRoot "mvnw.cmd") package @args
    $JarPath = Join-Path $ProjectRoot "target\webmirror-2.0.0.jar"
    if (Test-Path -LiteralPath $JarPath) {
        Write-Host ""
        Write-Host "Đóng gói hoàn tất: $JarPath" -ForegroundColor Green
    }
} finally {
    Pop-Location
}
