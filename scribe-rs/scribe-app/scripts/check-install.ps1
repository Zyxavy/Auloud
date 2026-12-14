param([string]$InstallDir = "$env:LOCALAPPDATA\Auloud Scribe")

$ErrorActionPreference = 'Stop'
$install = (Get-Item -LiteralPath $InstallDir).FullName
$helper = Join-Path $install 'helper'
$licenses = Join-Path $install 'licenses'

function Assert-InstalledFile([string]$Root, [string]$Relative, [string]$Hash) {
    if (!$Relative -or $Relative -match '(^|[\\/])\.\.([\\/]|$)|:|^[\\/]' -or $Hash -notmatch '^[a-f0-9]{64}$') {
        throw "Invalid manifest entry for $Relative"
    }
    $path = Join-Path $Root $Relative
    if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $Hash) {
        throw "SHA-256 mismatch for $path"
    }
}

if (!(Test-Path -LiteralPath (Join-Path $install 'scribe-app.exe') -PathType Leaf)) {
    throw "Cannot find scribe-app.exe in $install"
}
$manifest = Get-Content -LiteralPath (Join-Path $helper 'helper-manifest.json') -Raw -Encoding UTF8 | ConvertFrom-Json
if ($manifest.variant -ne 'cpu') { throw 'Expected the CPU helper.' }
$binary = @($manifest.files | Where-Object path -eq 'scribe-orchestrator.exe')
if ($binary.Count -ne 1 -or !$manifest.scribe.version -or
    $manifest.orchestrator.profile -ne 'release' -or
    $manifest.orchestrator.version -ne $manifest.scribe.version -or
    $manifest.orchestrator.sha256 -ne $binary[0].sha256) {
    throw 'Expected a matching release orchestrator in the helper manifest.'
}
foreach ($name in 'python/python.exe', 'ffmpeg/ffmpeg.exe', 'ffmpeg/ffprobe.exe', 'gpu-requirements.txt') {
    if ($name -notin $manifest.files.path) { throw "Missing helper entry for $name" }
}
foreach ($file in $manifest.files) {
    Assert-InstalledFile $helper $file.path $file.sha256
}
$entries = Get-Content -LiteralPath (Join-Path $licenses 'MANIFEST.sha256') -Encoding UTF8
$names = foreach ($entry in $entries) {
    if ($entry -notmatch '^([a-f0-9]{64})  (.+)$') { throw "Malformed license entry $entry" }
    Assert-InstalledFile $licenses $Matches[2] $Matches[1]
    $Matches[2]
}
foreach ($name in 'NOTICE.txt', 'SOURCE_OFFER.txt', 'THIRD_PARTY_LICENSES.txt', 'sbom.cdx.json') {
    if ($name -notin $names) { throw "Missing license entry for $name" }
}
Write-Output "Verified $($manifest.files.Count) CPU helper files and $($names.Count) license files in $install"
