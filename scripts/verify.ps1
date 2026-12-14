param(
    [Parameter(Mandatory, Position = 0)]
    [ValidateSet('scribe')]
    [string]$Project,
    [switch]$Quick
)

$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot "../$Project")
try {
    foreach ($tool in 'uv', 'ffmpeg', 'ffprobe') {
        Get-Command $tool -CommandType Application -ErrorAction Stop | Out-Null
    }
    if (-not (Test-Path '../spec/fixtures/valid-bundle/manifest.json' -PathType Leaf)) {
        throw 'Missing spec/fixtures/valid-bundle/manifest.json. Check out the shared fixtures.'
    }

    uv run --locked --extra ui ruff check --select E9,F63,F7,F82 .
    if ($LASTEXITCODE) { throw 'Scribe lint failed.' }

    $tests = @()
    if ($Quick) {
        Write-Host 'Quick check only. Skipping the wheel build and the rest of the suite.'
        $tests = @('tests/test_architecture.py', 'tests/test_build.py', 'tests/test_validate.py')
    } else {
        uv build --wheel --out-dir (Join-Path ([IO.Path]::GetTempPath()) 'auloud-wheels')
        if ($LASTEXITCODE) { throw 'Scribe wheel build failed.' }
    }
    uv run --locked --extra ui pytest -rs @tests
    if ($LASTEXITCODE) { throw 'Scribe tests failed. See pytest output above.' }
} finally {
    Pop-Location
}
