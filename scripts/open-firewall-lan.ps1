# Mở Windows Firewall trên Máy A (Server) cho phép Máy B trong mạng LAN kết nối:
#   - TCP 8000      : WebMirror REST API + SSE Server
#   - TCP 8100-8199 : MirrorHttpServer xem bản sao cục bộ qua mạng LAN
# Cần chạy PowerShell bằng quyền Administrator (Run as Administrator).
$ErrorActionPreference = "Stop"

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator
)
if (-not $isAdmin) {
    Write-Host "Vui lòng mở PowerShell bằng quyền Administrator (Run as Administrator) rồi chạy lại script này!" -ForegroundColor Red
    exit 1
}

$rules = @(
    @{ Name = "WebMirror API Server (TCP 8000)"; Port = "8000" },
    @{ Name = "WebMirror Mirror Preview LAN (TCP 8100-8199)"; Port = "8100-8199" }
)

foreach ($r in $rules) {
    $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
    if ($existing) {
        Remove-NetFirewallRule -DisplayName $r.Name
    }
    New-NetFirewallRule -DisplayName $r.Name `
        -Direction Inbound `
        -Protocol TCP `
        -LocalPort $r.Port `
        -Action Allow `
        -Profile Private,Domain,Public | Out-Null
    Write-Host "[OK] Đã mở Firewall: $($r.Name)" -ForegroundColor Green
}

Write-Host ""
Write-Host "Hoàn tất! Bây giờ bạn có thể chạy .\scripts\run-server-lan.ps1 trên máy này." -ForegroundColor Cyan
