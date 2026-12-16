<#
.SYNOPSIS
Installs a user-downloaded Live2D Cubism SDK for Native into runtime/.cubism-sdk/ for optional p2lrt Host builds.
Official download:
  https://www.live2d.com/download/cubism-sdk/download-native/
#>
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$SourcePath
)

$ErrorActionPreference = "Stop"
$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$Dest = Join-Path $Here ".cubism-sdk"

if (-not (Test-Path -LiteralPath $SourcePath)) {
    throw "Path not found: $SourcePath"
}

if (Test-Path -LiteralPath $Dest) {
    Remove-Item -LiteralPath $Dest -Recurse -Force
}
New-Item -ItemType Directory -Path $Dest | Out-Null

$Item = Get-Item -LiteralPath $SourcePath
if (-not $Item.PSIsContainer) {
    if ($Item.Extension -ieq ".zip") {
        $Tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("p2l_cubism_" + [System.Guid]::NewGuid().ToString("N"))
        try {
            Expand-Archive -LiteralPath $Item.FullName -DestinationPath $Tmp -Force
            $CoreDir = Get-ChildItem -LiteralPath $Tmp -Directory -Recurse -Depth 3 | Where-Object { $_.Name -eq "Core" } | Select-Object -First 1
            if ($null -eq $CoreDir) {
                throw "Could not find a Core/ directory inside $($Item.FullName)"
            }
            Copy-Item -LiteralPath $CoreDir.FullName -Destination (Join-Path $Dest "Core") -Recurse
        } finally {
            if (Test-Path -LiteralPath $Tmp) { Remove-Item -LiteralPath $Tmp -Recurse -Force }
        }
    } else {
        $LibDir = Join-Path $Dest "lib"
        New-Item -ItemType Directory -Path $LibDir | Out-Null
        Copy-Item -LiteralPath $Item.FullName -Destination $LibDir
    }
} else {
    $DirectCore = Join-Path $Item.FullName "Core"
    if (Test-Path -LiteralPath $DirectCore) {
        Copy-Item -LiteralPath $DirectCore -Destination (Join-Path $Dest "Core") -Recurse
    } else {
        $CoreDir = Get-ChildItem -LiteralPath $Item.FullName -Directory -Recurse -Depth 3 | Where-Object { $_.Name -eq "Core" } | Select-Object -First 1
        if ($null -ne $CoreDir) {
            Copy-Item -LiteralPath $CoreDir.FullName -Destination (Join-Path $Dest "Core") -Recurse
        } else {
            $LibDir = Join-Path $Dest "lib"
            New-Item -ItemType Directory -Path $LibDir | Out-Null
            Copy-Item -Path (Join-Path $Item.FullName "*") -Destination $LibDir -Recurse
        }
    }
}

Write-Host "Installed Live2D Cubism Core into: $Dest"
Write-Host "  Default (.p2lrt only): cargo build --release"
Write-Host "  Optional Host (dyn):   `$env:CUBISM_SDK_ROOT = '$Dest'; cargo build --release --features cubism-host"
Write-Host "  Optional Host (link):  `$env:CUBISM_SDK_ROOT = '$Dest'; cargo build --release --features cubism-sdk"
