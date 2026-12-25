# RingMASTER Engine installer for Windows. Run as Administrator, in Windows PowerShell 5.1 or PowerShell 7.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 [-Yes] [-Sha256 HEX] [-Port N]
#       [-Allow lan|any|NET,NET] [-Listen all|loopback] [-NewToken]
#
# It says what it will do, asks (unless -Yes), checks the program's SHA-256, then installs:
#   C:\Program Files\RingMASTER Engine\        the program, this installer and the uninstaller
#   C:\Program Files\RingMASTER Engine\data\   settings, certificate, key, token hash; readable only by administrators and
#                                              the service. Program Files, because only an administrator can create files
#                                              there: nobody else can prepare a folder for the installer to trust.
#   the service ringmaster-engine, as its own account NT SERVICE\ringmaster-engine, which is not an administrator
#   one inbound firewall rule for the program, limited to the networks it answers
# Run again with a newer bundle to upgrade: settings, key, certificate and token are kept, so the pairing stays. If the new
# version does not start, the version that worked is put back.
[CmdletBinding()]
param(
    [switch]$Yes,
    [string]$Sha256,
    [int]$Port,
    [string]$Allow,
    [ValidateSet('all', 'loopback')][string]$Listen,
    [switch]$NewToken
)
Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'

$name = 'ringmaster-engine'
$title = 'RingMASTER Engine'
$account = "NT SERVICE\$name"
$lib = Join-Path $env:ProgramFiles $title
$data = Join-Path $lib 'data'
$exe = Join-Path $lib "$name.exe"
$old = Join-Path $lib "$name.previous.exe"
$conf = Join-Path $data 'engine.conf'
$hash = Join-Path $data 'token.sha256'
# none, stopped (only the service was stopped), first or upgrade: what there is to put back after a failure.
$script:changed = 'none'

function Say([string]$Text) { Write-Output $Text }

function Stop-Install([string]$Why) { throw $Why }

# Native programs report by exit code; PowerShell does not stop on it. 2>&1 would turn their messages into errors.
function Invoke-Engine([string]$Program, [string[]]$Arguments) {
    $out = & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { Stop-Install "the program could not do: $($Arguments[0])." }
    $out
}

function Invoke-Tool([string]$Program, [string[]]$Arguments) {
    $out = & (Join-Path $env:SystemRoot "System32\$Program") @Arguments
    if ($LASTEXITCODE -ne 0) { Stop-Install "$Program failed: $(($out | Select-Object -Last 1))" }
}

function Get-EngineService { Get-CimInstance Win32_Service -Filter "Name='$name'" }

# The service manager's own process must run and hold the port. Another program on that port never counts.
function Test-Ready([int]$OnPort) {
    $service = Get-EngineService
    if (-not $service -or $service.State -ne 'Running' -or -not $service.ProcessId) { return $false }
    [bool](Get-NetTCPConnection -State Listen -LocalPort $OnPort -ErrorAction SilentlyContinue |
        Where-Object { $_.OwningProcess -eq $service.ProcessId })
}

function Wait-Ready([int]$OnPort) {
    for ($i = 0; $i -lt 30; $i++) {
        if (Test-Ready $OnPort) { return $true }
        Start-Sleep -Milliseconds 500
    }
    $false
}

# The program that worked, with its settings and token hash. The program is put in place last, so where it stands the copy
# is whole.
function Save-LastVersion {
    Remove-LastVersion
    foreach ($file in $conf, $hash) {
        if (Test-Path -LiteralPath $file) { Copy-Item -LiteralPath $file -Destination "$file.previous" -Force }
    }
    Copy-Item -LiteralPath $exe -Destination "$old.part" -Force
    Move-Item -LiteralPath "$old.part" -Destination $old -Force
}

function Restore-LastVersion {
    Copy-Item -LiteralPath $old -Destination $exe -Force
    foreach ($file in $conf, $hash) {
        if (Test-Path -LiteralPath "$file.previous") { Copy-Item -LiteralPath "$file.previous" -Destination $file -Force }
    }
}

# The program goes first: without it the others are not taken for a whole copy.
function Remove-LastVersion {
    foreach ($file in $old, "$old.part", "$conf.previous", "$hash.previous") {
        if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force }
    }
}

function Stop-Engine {
    if (Get-Service $name -ErrorAction SilentlyContinue) {
        Stop-Service $name -Force -ErrorAction SilentlyContinue
        (Get-Service $name).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(20))
    }
}

function Set-Rule([string]$AllowText, [string]$ListenText) {
    Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    if ($ListenText -eq 'loopback') { return }
    $from = switch ($AllowText) {
        # The same networks the Engine itself answers (config.rs).
        'lan' { '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16', '169.254.0.0/16', '100.64.0.0/10', 'fc00::/7', 'fe80::/10' }
        'any' { 'Any' }
        default { $AllowText -split ',' }
    }
    $rule = @{
        Name = $name; DisplayName = $title; Description = 'Lets RingMASTER read hardware and performance reports.'
        Direction = 'Inbound'; Action = 'Allow'; Protocol = 'TCP'; Program = $exe; RemoteAddress = $from
    }
    New-NetFirewallRule @rule | Out-Null
}

try {
    # --- Checks; nothing is changed here ---
    $me = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
    if (-not $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        Stop-Install 'open PowerShell as Administrator and run this again.'
    }
    if ([Environment]::OSVersion.Version.Build -lt 17763) { Stop-Install 'it needs Windows 10 version 1809, Windows Server 2019 or later.' }
    $machine = [Environment]::GetEnvironmentVariable('PROCESSOR_ARCHITECTURE', 'Machine')
    if ($machine -ne 'AMD64') { Stop-Install "this system is $machine; the Engine for Windows is built for x86_64." }

    $installedCopy = $PSScriptRoot -eq $lib
    if ($installedCopy) {
        $source = $exe
        if (-not (Test-Path -LiteralPath $exe)) { Stop-Install 'the installed program is missing. Run the installer from a bundle.' }
        if (-not ($NewToken -or $Port -or $Allow -or $Listen)) { Stop-Install 'give -NewToken, -Port, -Allow or -Listen; an upgrade needs a newer bundle.' }
    } else {
        $source = Join-Path $PSScriptRoot "$name-x86_64.exe"
        foreach ($file in $source, (Join-Path $PSScriptRoot 'uninstall.ps1')) {
            if (-not (Test-Path -LiteralPath $file)) { Stop-Install "$(Split-Path $file -Leaf) is not beside this installer." }
        }
        if (-not $Sha256) {
            $line = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'SHA256SUMS') | Where-Object { $_ -match "^[0-9a-f]{64} [ *]$name-x86_64\.exe$" }
            if (-not $line) { Stop-Install 'give -Sha256, or put SHA256SUMS beside the program.' }
            $Sha256 = $line.Substring(0, 64)
        }
        if ($Sha256 -notmatch '^[0-9a-fA-F]{64}$') { Stop-Install 'the expected SHA-256 is not 64 hex digits.' }
        $got = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash
        if ($got -ne $Sha256) { Stop-Install "the program's SHA-256 is $($got.ToLowerInvariant()), not the expected one. Nothing was changed." }
    }

    $service = Get-EngineService
    if ($service -and $service.PathName -notlike "`"$exe`"*") { Stop-Install "another program already has a service called $name." }
    $first = -not ($service -and (Test-Path -LiteralPath (Join-Path $data 'key.pk8')))

    $settings = @{ port = '8696'; allow = 'lan'; listen = 'all' }
    if (Test-Path -LiteralPath $conf) {
        foreach ($line in Get-Content -LiteralPath $conf) {
            if ($line -match '^\s*(port|allow|listen)\s*=\s*(\S.*?)\s*$') { $settings[$Matches[1]] = $Matches[2] }
        }
    }
    # Asked before anything stops: only a version that works is worth keeping in place of an older copy.
    $running = [int]$settings.port
    $works = -not $first -and (Test-Ready $running)
    if ($Port) { $settings.port = "$Port" }
    if ($Allow) { $settings.allow = $Allow -replace '\s', '' }
    if ($Listen) { $settings.listen = $Listen }
    $number = [int]$settings.port
    if ($number -lt 1 -or $number -gt 65535) { Stop-Install 'the port must be 1 to 65535.' }
    $version = ((Invoke-Engine $source @('version')) -split ' ')[1]

    Say "$title $version. This will:"
    Say "  - put the program in $lib"
    Say "  - keep its settings, certificate, key and pairing token in $data, for administrators and the service only"
    Say "  - install and start the service $name as its own account, which is not an administrator"
    if ($settings.listen -eq 'loopback') {
        Say "  - listen on 127.0.0.1 TCP port $number"
    } else {
        $who = if ($settings.allow -eq 'lan') { 'local networks and tailnets' } else { $settings.allow }
        Say "  - listen on TCP port $number, answering only $who, with one Windows Firewall rule for that"
    }
    Say 'The Engine only reads: hardware and performance numbers, kept in memory for up to a day.'
    Say 'It runs no commands it is sent and changes nothing.'
    if (-not $Yes) {
        if ((Read-Host 'Continue? [y/N]') -notmatch '^(y|yes)$') { Say 'Nothing was changed.'; exit 0 }
    }

    # --- The work ---
    $script:changed = if ($first) { 'first' } else { 'stopped' }
    New-Item -ItemType Directory -Force -Path $lib | Out-Null
    Stop-Engine
    if (-not $first) {
        # A copy that is still here is from an upgrade that failed twice. It is the last version that worked, so a program
        # that does not run never takes its place.
        if ($works -or -not (Test-Path -LiteralPath $old)) { Save-LastVersion }
        $script:changed = 'upgrade'
    }
    if (-not $installedCopy) {
        Copy-Item -LiteralPath $source -Destination $exe -Force
        # The copy is checked too: this is the file that will run.
        if ((Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -ne $Sha256) { Stop-Install 'the program changed while it was copied.' }
        foreach ($file in 'install.ps1', 'uninstall.ps1') {
            Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination (Join-Path $lib $file) -Force
        }
    }
    if (-not $service) {
        New-Service -Name $name -DisplayName $title -StartupType Automatic -BinaryPathName "`"$exe`" service --dir `"$data`"" `
            -Description 'Read-only hardware and performance reports for RingMASTER.' | Out-Null
    }
    # Its own account, no privilege but the one every program has, and a restart after a crash.
    Invoke-Tool 'sc.exe' @('config', $name, 'obj=', $account)
    Invoke-Tool 'sc.exe' @('privs', $name, 'SeChangeNotifyPrivilege')
    Invoke-Tool 'sc.exe' @('failure', $name, 'reset=', '86400', 'actions=', 'restart/5000/restart/5000/restart/60000')

    New-Item -ItemType Directory -Force -Path $data | Out-Null
    # By SID, because the names differ by language: SYSTEM and Administrators in full, the service may only read.
    Invoke-Tool 'icacls.exe' @($data, '/inheritance:r', '/grant:r', '*S-1-5-18:(OI)(CI)F', '*S-1-5-32-544:(OI)(CI)F', "${account}:(OI)(CI)RX", '/Q')
    Set-Content -LiteralPath $conf -Encoding Ascii -Value @("port=$number", "allow=$($settings.allow)", "listen=$($settings.listen)")
    Invoke-Engine $exe @('config-check', '--dir', $data) | Out-Null

    $token = $null
    if ($first) { $made = Invoke-Engine $exe @('init', '--dir', $data, '--force') }
    elseif ($NewToken) { $made = Invoke-Engine $exe @('new-token', '--dir', $data) }
    else { $made = @() }
    foreach ($line in $made) { if ($line -like 'TOKEN=*') { $token = $line.Substring(6) } }
    if (($first -or $NewToken) -and -not $token) { Stop-Install 'the program made no token.' }
    $fingerprint = Invoke-Engine $exe @('fingerprint', '--dir', $data)

    Set-Rule $settings.allow $settings.listen
    Start-Service $name -ErrorAction SilentlyContinue
    if (-not (Wait-Ready $number)) { Stop-Install "the service was not ready on port $number (is the port in use?)." }

    $script:changed = 'none'
    try { Remove-LastVersion } catch { Say "Copies of the previous version could not be deleted from ${lib}: $($_.Exception.Message)" }
    Say ''
    Say "$title $version is running on port $number."
    Say 'Certificate SHA-256 (RingMASTER shows the same when you pair):'
    Say "  $fingerprint"
    if ($token) {
        Say 'Pairing token, shown this once (enter it in RingMASTER):'
        Say "  $token"
        Say "RINGMASTER-ENGINE-PAIRING version=$version port=$number sha256=$fingerprint token=$token"
    } else {
        Say "The pairing token is unchanged. To make a new one, run $lib\install.ps1 -NewToken"
        Say "RINGMASTER-ENGINE-READY version=$version port=$number sha256=$fingerprint"
    }
    exit 0
} catch {
    $why = $_.Exception.Message
    $after = ''
    if ($script:changed -eq 'upgrade') {
        $after = ' Putting the previous version back failed too; run the installer again.'
        try {
            Stop-Engine
            Restore-LastVersion
            $before = @{ port = '8696'; allow = 'lan'; listen = 'all' }
            foreach ($line in Get-Content -LiteralPath $conf) { if ($line -match '^(port|allow|listen)=(.+)$') { $before[$Matches[1]] = $Matches[2] } }
            Set-Rule $before.allow $before.listen
            Start-Service $name
            if (Wait-Ready ([int]$before.port)) {
                $after = ' The previous version is running again, with the pairing token it had.'
                Remove-LastVersion
            }
        } catch { $after += " ($($_.Exception.Message))" }
    } elseif ($script:changed -eq 'stopped') {
        $after = ' Nothing was changed.'
        if ($works) {
            Start-Service $name -ErrorAction SilentlyContinue
            if (-not (Wait-Ready $running)) { $after += " Check that the service $name is running." }
        }
    } elseif ($script:changed -eq 'first') {
        Stop-Service $name -Force -ErrorAction SilentlyContinue
        $after = " Run the installer again, or remove it: $lib\uninstall.ps1"
    }
    [Console]::Error.WriteLine("$title was not installed: $why$after")
    exit 1
}
