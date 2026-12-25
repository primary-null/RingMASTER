# Removes the RingMASTER Engine from Windows: the service, the firewall rule, the program, its settings and its token.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File "C:\Program Files\RingMASTER Engine\uninstall.ps1" [-Yes]
[CmdletBinding()]
param([switch]$Yes)
Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'

$name = 'ringmaster-engine'
$lib = Join-Path $env:ProgramFiles 'RingMASTER Engine'
try {
    $me = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
    if (-not $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'open PowerShell as Administrator and run this again.' }
    $service = Get-CimInstance Win32_Service -Filter "Name='$name'"
    if ($service -and $service.PathName -notlike "`"$lib\*") { throw "the service $name belongs to another program." }
    if (-not $Yes) {
        Write-Output "This removes the service $name, its firewall rule and $lib with its certificate and pairing token."
        if ((Read-Host 'Continue? [y/N]') -notmatch '^(y|yes)$') { Write-Output 'Nothing was changed.'; exit 0 }
    }
    if ($service) {
        Stop-Service $name -Force
        (Get-Service $name).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(20))
        & (Join-Path $env:SystemRoot 'System32\sc.exe') delete $name | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Windows did not delete the service.' }
    }
    Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    # A folder that is in use as the current one cannot be deleted.
    Set-Location $env:SystemRoot
    for ($i = 0; (Test-Path -LiteralPath $lib) -and $i -lt 20; $i++) {
        Remove-Item -LiteralPath $lib -Recurse -Force -ErrorAction SilentlyContinue
        if (Test-Path -LiteralPath $lib) { Start-Sleep -Milliseconds 500 }
    }
    if (Test-Path -LiteralPath $lib) { throw "$lib could not be deleted. Something may have a file there open." }
    Write-Output 'RingMASTER Engine was removed.'
    Write-Output 'RINGMASTER-ENGINE-REMOVED'
    exit 0
} catch {
    [Console]::Error.WriteLine("RingMASTER Engine was not removed: $($_.Exception.Message)")
    exit 1
}
