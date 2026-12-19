# Chạy toàn bộ bộ kiểm thử JUnit 5 cho WebMirror (Java 21)
$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $ProjectRoot
try {
    & (Join-Path $ProjectRoot "mvnw.cmd") test @args
} finally {
    Pop-Location
}
