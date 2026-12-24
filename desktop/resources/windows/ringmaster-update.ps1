[CmdletBinding()]
param(
    [switch]$Check,
    [switch]$Yes,
    [switch]$Help
)

$ErrorActionPreference = 'Stop'
if ($Check -and $Yes) {
    [Console]::Error.WriteLine('Choose -Check or -Yes.')
    exit 2
}

$image = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$launcher = Join-Path $image 'ringmaster.exe'
$options = @('--update')
if ($Help) { $options += '--help' }
elseif ($Check) { $options += '--check' }
elseif ($Yes) { $options += '--yes' }

if ($Check -or $Help -or $env:RINGMASTER_DISABLE_UPDATES -eq '1') {
    exit (Start-Process -FilePath $launcher -ArgumentList $options -NoNewWindow -Wait -PassThru).ExitCode
}

# The console process must outlive the MSI without keeping the installed launcher or JVM mapped.
$temp = (Resolve-Path -LiteralPath (Join-Path $env:LOCALAPPDATA 'Temp')).ProviderPath
$copyName = 'RingMASTER-update-cli-' + [Guid]::NewGuid().ToString('N')
$copy = [IO.Path]::GetFullPath((Join-Path $temp $copyName))
$exitCode = 1
try {
    $acl = [Security.AccessControl.DirectorySecurity]::new()
    $acl.SetAccessRuleProtection($true, $false)
    $user = [Security.Principal.WindowsIdentity]::GetCurrent().User
    $acl.SetOwner($user)
    $rule = [Security.AccessControl.FileSystemAccessRule]::new(
        $user, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow'
    )
    $acl.AddAccessRule($rule)
    # Set the ACL before copying any executable material.
    New-Item -ItemType Directory -Path $copy | Out-Null
    Set-Acl -LiteralPath $copy -AclObject $acl
    Get-ChildItem -LiteralPath $image -Force | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination $copy -Recurse -Force
    }
    $process = Start-Process -FilePath (Join-Path $copy 'ringmaster.exe') -ArgumentList $options -NoNewWindow -Wait -PassThru
    $exitCode = $process.ExitCode
}
catch {
    [Console]::Error.WriteLine("The update command could not run. $($_.Exception.Message)")
}
finally {
    if (Test-Path -LiteralPath $copy -PathType Container) {
        $resolved = (Resolve-Path -LiteralPath $copy).ProviderPath
        if ($resolved -eq $copy -and (Split-Path -Parent $resolved) -eq $temp) {
            Remove-Item -LiteralPath $resolved -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}
exit $exitCode
