$ErrorActionPreference = 'Stop'

$app = Split-Path -Parent $PSScriptRoot
$repo = (Resolve-Path (Join-Path $app '../..')).Path
$resources = Join-Path $app 'src-tauri/resources'
$helper = Join-Path $resources 'helper'
$cache = Join-Path $repo 'logs/installer-helper-cache'

Push-Location (Join-Path $repo 'scribe')
try {
    uv run python dev/package_helper.py --variant cpu --out $helper --cache-dir $cache
    if ($LASTEXITCODE -ne 0) {
        throw "CPU helper staging failed (exit $LASTEXITCODE)."
    }
    $manifest = Get-Content -LiteralPath (Join-Path $helper 'helper-manifest.json') -Raw | ConvertFrom-Json
    $version = (Get-Content -LiteralPath (Join-Path $app 'package.json') -Raw | ConvertFrom-Json).version
    $ffmpeg = Join-Path $cache $manifest.ffmpeg.asset
    uv run python dev/gen_licenses.py --tauri --artifact $resources --ffmpeg-archive $ffmpeg --app-version $version
    if ($LASTEXITCODE -ne 0) {
        throw "License generation failed (exit $LASTEXITCODE)."
    }
} finally {
    Pop-Location
}
