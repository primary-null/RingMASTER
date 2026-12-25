# Tests the Windows installer for real: it installs, changes, breaks and removes the service. Only for a throwaway Windows
# (a CI runner or Windows Sandbox), as Administrator.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File test-install.ps1 -Bundle ringmaster-engine-...-windows-x86_64.zip -Throwaway
param([Parameter(Mandatory)][string]$Bundle, [switch]$Throwaway)
Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'
if (-not $Throwaway) { throw 'This changes the system. Add -Throwaway on a system made for it.' }

$lib = Join-Path $env:ProgramFiles 'RingMASTER Engine'
$data = Join-Path $lib 'data'
$script:failed = 0
function Check([string]$What, [bool]$Ok) {
    if ($Ok) { Write-Output "ok    $What" } else { Write-Output "FAIL  $What"; $script:failed++ }
}
# Its own process, as the app and a person run it. Returns the output and sets $script:code.
function Run([string]$Script, [string[]]$Arguments) {
    $psi = New-Object Diagnostics.ProcessStartInfo 'powershell.exe'
    $psi.Arguments = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$Script`" $($Arguments -join ' ')"
    $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    $p = [Diagnostics.Process]::Start($psi)
    $err = $p.StandardError.ReadToEndAsync()
    $out = $p.StandardOutput.ReadToEnd()
    $p.WaitForExit()
    $script:code = $p.ExitCode
    "$out`n$($err.Result)"
}
function Field([string]$Text, [string]$Name) { if ($Text -match "RINGMASTER-ENGINE-\w+ .*\b$Name=(\S+)") { $Matches[1] } }

Add-Type -TypeDefinition @'
using System; using System.IO; using System.Net.Security; using System.Net.Sockets; using System.Security.Authentication; using System.Text;
public static class Ask {
    public static string Get(int port, string path, string token) {
        using (var c = new TcpClient("127.0.0.1", port))
        using (var s = new SslStream(c.GetStream(), false, (a, b, d, e) => true)) {
            s.AuthenticateAsClient("engine", null, SslProtocols.Tls12, false);
            var q = Encoding.ASCII.GetBytes("GET " + path + " HTTP/1.1\r\nHost: engine\r\nAuthorization: Bearer " + token + "\r\n\r\n");
            s.Write(q, 0, q.Length);
            return new StreamReader(s).ReadToEnd();
        }
    }
}
'@

$work = Join-Path $env:TEMP "engine-test-$([guid]::NewGuid().ToString('N'))"
Expand-Archive -LiteralPath $Bundle -DestinationPath $work
$from = (Get-ChildItem $work -Directory).FullName
$install = Join-Path $from 'install.ps1'

$out = Run $install @('-Yes', '-Sha256', ('0' * 64))
Check 'a wrong hash installs nothing' ($code -eq 1 -and -not (Test-Path $lib) -and $out -match 'Nothing was changed')

$out = Run $install @('-Yes')
$token = Field $out 'token'
Check 'it installs and prints one pairing line' ($code -eq 0 -and $token -and (Field $out 'sha256') -match '^[0-9a-f]{64}$')
if ($code -ne 0) { Write-Output $out; exit 1 }
$service = Get-CimInstance Win32_Service -Filter "Name='ringmaster-engine'"
Check 'the service runs as its own account and starts with Windows' ($service.State -eq 'Running' -and $service.StartName -eq 'NT SERVICE\ringmaster-engine' -and $service.StartMode -eq 'Auto')
$who = [Ask]::Get(8696, '/v1/whoami', $token)
Check 'it answers with its token, without administrator rights' ($who -match '200 OK' -and $who -match '"root":false' -and $who -match '"os_id":"windows"')
Check 'a wrong token is refused' ([Ask]::Get(8696, '/v1/whoami', 'AAAAA-AAAAA-AAAAA-AAAAA-AAAAA') -match ' 401 ')
Start-Sleep -Seconds 3
$metrics = [Ask]::Get(8696, '/v1/metrics', $token)
foreach ($m in 'cpu.user', 'core.busy', 'mem.total', 'disk.read') { Check "the service account can read $m" ($metrics -match "`"$([regex]::Escape($m))`"") }
Write-Output "      net.in seen: $($metrics -match 'net.in')"

$acl = Get-Acl $data
$others = $acl.Access | ForEach-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value } |
    Where-Object { $_ -notin 'S-1-5-18', 'S-1-5-32-544' -and $_ -notlike 'S-1-5-80-*' }
Check 'only SYSTEM, administrators and the service can open the settings and key' ($acl.AreAccessRulesProtected -and -not $others)
$writes = $acl.Access | Where-Object { "$($_.IdentityReference)" -like '*ringmaster-engine' -and "$($_.FileSystemRights)" -match 'Write|Modify|Full' }
Check 'the service cannot change its own settings' (-not $writes)
$rule = Get-NetFirewallRule -Name 'ringmaster-engine'
$remote = @(($rule | Get-NetFirewallAddressFilter).RemoteAddress)
Check 'the firewall rule is for this program and local networks only' (($rule | Get-NetFirewallApplicationFilter).Program -eq "$lib\ringmaster-engine.exe" -and $remote.Count -ge 7 -and $remote -notcontains 'Any')

$print = Field $out 'sha256'
$out = Run $install @('-Yes')
Check 'an upgrade keeps the certificate and the token' ($code -eq 0 -and (Field $out 'sha256') -eq $print -and $out -match 'ENGINE-READY' -and [Ask]::Get(8696, '/v1/whoami', $token) -match '200 OK')

$out = Run (Join-Path $lib 'install.ps1') @('-Yes', '-NewToken', '-Port', '8697')
$second = Field $out 'token'
Check 'the installed copy changes the token and the port' ($code -eq 0 -and $second -and $second -ne $token -and [Ask]::Get(8697, '/v1/whoami', $second) -match '200 OK' -and [Ask]::Get(8697, '/v1/whoami', $token) -match ' 401 ')

# The port of the next runs is taken, so the service cannot start with it.
$holder = New-Object Net.Sockets.TcpListener([Net.IPAddress]::IPv6Any, 8699)
$holder.Server.DualMode = $true; $holder.Server.ExclusiveAddressUse = $true; $holder.Start()
function Works([string]$Token) { [Ask]::Get(8697, '/v1/whoami', $Token) -match '200 OK' }
$out = Run (Join-Path $lib 'install.ps1') @('-Yes', '-Port', '8699')
Check 'a port in use puts the working settings back' ($code -eq 1 -and $out -match 'previous version is running again' -and (Works $second))
Check 'the rollback leaves no copies behind' (-not (Get-ChildItem $lib -Recurse -Filter '*.previous*'))
Check 'a failure shows no token' ($out -notmatch 'token=')

$out = Run (Join-Path $lib 'install.ps1') @('-Yes', '-NewToken', '-Port', '8699')
Check 'a new token that could not be used gives the old one back' ($code -eq 1 -and $out -match 'previous version is running again' -and (Works $second))
Check 'that failure shows no token and leaves no copies' ($out -notmatch 'token=' -and -not (Get-ChildItem $lib -Recurse -Filter '*.previous*'))

# As after an upgrade that failed and could not be put back: the program does not run, and the good copy is still there.
$exe = Join-Path $lib 'ringmaster-engine.exe'
$old = Join-Path $lib 'ringmaster-engine.previous.exe'
$good = (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash
Stop-Service 'ringmaster-engine' -Force
(Get-Service 'ringmaster-engine').WaitForStatus('Stopped', [TimeSpan]::FromSeconds(20))
Copy-Item -LiteralPath $exe -Destination $old
foreach ($file in 'engine.conf', 'token.sha256') { Copy-Item -LiteralPath (Join-Path $data $file) -Destination (Join-Path $data "$file.previous") }
Set-Content -LiteralPath $exe -Encoding Ascii -Value 'not a program'
Set-Content -LiteralPath (Join-Path $data 'token.sha256') -Encoding Ascii -Value ('0' * 64)
$out = Run $install @('-Yes', '-Port', '8699')
Check 'a program that does not run never replaces the good copy' ($code -eq 1 -and $out -match 'previous version is running again' -and
    (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -eq $good -and (Works $second))
$holder.Stop()

# Nothing can be copied while the copy's place is taken by a folder, so the upgrade stops before it changes anything.
New-Item -ItemType Directory -Path "$old.part\full" | Out-Null
$out = Run $install @('-Yes', '-NewToken')
Check 'an upgrade that cannot keep a copy changes nothing' ($code -eq 1 -and $out -match 'Nothing was changed' -and $out -notmatch 'token=' -and (Works $second))
if (Test-Path -LiteralPath "$old.part") { Remove-Item -LiteralPath "$old.part" -Recurse -Force }
$out = Run $install @('-Yes')
Check 'the next upgrade works again and leaves no copies' ($code -eq 0 -and (Works $second) -and -not (Get-ChildItem $lib -Recurse -Filter '*.previous*'))

$out = Run (Join-Path $lib 'uninstall.ps1') @('-Yes')
if ($code -ne 0) { Write-Output $out }
Check 'removal leaves nothing' ($code -eq 0 -and $out -match 'RINGMASTER-ENGINE-REMOVED' -and -not (Test-Path $lib) -and
    -not (Get-Service 'ringmaster-engine' -ErrorAction SilentlyContinue) -and -not (Get-NetFirewallRule -Name 'ringmaster-engine' -ErrorAction SilentlyContinue))
Remove-Item -Recurse -Force $work
Write-Output "$script:failed failed"
exit [Math]::Min($script:failed, 1)
