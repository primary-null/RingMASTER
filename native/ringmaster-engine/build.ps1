# Builds the RingMASTER Engine for Windows x86_64 and packs the bundle the app hands to a guest.
#
#   pwsh native/ringmaster-engine/build.ps1 [-Out DIR]     (default: native/ringmaster-engine/dist)
#
# The C runtime is linked in, so the program runs on a Windows without the Visual C++ files.
# A program built on a developer's system is for testing only; releases come from the release workflow.
param([string]$Out = (Join-Path $PSScriptRoot 'dist'))
Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'

$target = 'x86_64-pc-windows-msvc'
$env:RUSTFLAGS = '-C target-feature=+crt-static -C control-flow-guard=yes'
cargo build --release --locked --target $target --manifest-path (Join-Path $PSScriptRoot 'Cargo.toml')
if ($LASTEXITCODE -ne 0) { throw 'The build failed.' }
$targets = (cargo metadata --format-version 1 --no-deps --manifest-path (Join-Path $PSScriptRoot 'Cargo.toml') | ConvertFrom-Json)
$version = $targets.packages[0].version
$program = Join-Path $targets.target_directory "$target/release/ringmaster-engine.exe"

$name = "ringmaster-engine-$version-windows-x86_64"
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$work = Join-Path $Out ".build.$([guid]::NewGuid().ToString('N'))"
try {
    $stage = New-Item -ItemType Directory -Path (Join-Path $work $name)
    Copy-Item $program (Join-Path $stage 'ringmaster-engine-x86_64.exe')
    Copy-Item (Join-Path $PSScriptRoot 'install/install.ps1'), (Join-Path $PSScriptRoot 'install/uninstall.ps1') $stage
    $sums = foreach ($file in 'ringmaster-engine-x86_64.exe', 'install.ps1', 'uninstall.ps1') {
        "$((Get-FileHash (Join-Path $stage $file) -Algorithm SHA256).Hash.ToLowerInvariant())  $file"
    }
    Set-Content -Path (Join-Path $stage 'SHA256SUMS') -Encoding ascii -Value $sums
    Compress-Archive -Path $stage -DestinationPath (Join-Path $work "$name.zip")
    Move-Item -Force (Join-Path $work "$name.zip") $Out
    $hash = (Get-FileHash (Join-Path $Out "$name.zip") -Algorithm SHA256).Hash.ToLowerInvariant()
    Set-Content -Path (Join-Path $Out "ringmaster-engine-$version-windows-SHA256SUMS") -Encoding ascii -Value "$hash  $name.zip"
    "$hash  $name.zip"
} finally {
    Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}
