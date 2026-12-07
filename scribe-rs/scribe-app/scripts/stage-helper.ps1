$ErrorActionPreference = 'Stop'

$app = Split-Path -Parent $PSScriptRoot
$repo = (Resolve-Path (Join-Path $app '../..')).Path
$helper = Join-Path $app 'src-tauri/resources/helper'
$cache = Join-Path $repo 'logs/installer-helper-cache'

Push-Location (Join-Path $repo 'scribe')
try {
    uv run python dev/package_helper.py --variant cpu --out $helper --cache-dir $cache
    if ($LASTEXITCODE -ne 0) {
        throw "CPU helper staging failed (exit $LASTEXITCODE)."
    }
} finally {
    Pop-Location
}
