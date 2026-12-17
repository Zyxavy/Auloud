param(
    [Parameter(Mandatory, Position = 0)]
    [ValidateSet('scribe', 'player', 'desktop')]
    [string]$Project,
    [switch]$Quick,
    [ValidatePattern('^emulator-[0-9]+$')]
    [string]$Serial,
    [ValidatePattern('^[1-9][0-9]*/[1-9][0-9]*$')]
    [string]$Shard
)

$ErrorActionPreference = 'Stop'
if ($Serial -and $Project -ne 'player') { throw '-Serial requires player.' }
if ($Shard -and $Project -ne 'scribe') { throw '-Shard requires scribe.' }
if ($Shard -and $Quick) { throw '-Shard cannot be combined with -Quick.' }
$shardIndex = 0
$shardTotal = 0
if ($Shard) {
    $parts = $Shard.Split('/')
    $shardIndex = [int]$parts[0]
    $shardTotal = [int]$parts[1]
    if ($shardIndex -gt $shardTotal) { throw "Invalid -Shard '$Shard': index exceeds total." }
}

$directory = if ($Project -eq 'desktop') { 'scribe-rs/scribe-app' } else { $Project }
Push-Location (Join-Path $PSScriptRoot "../$directory")
try {
    if ($Project -eq 'player') {
        uv run --no-project --python 3.13 python -m unittest discover -s tools
        if ($LASTEXITCODE) { throw 'Player automation tests failed.' }
        $tasks = @(':app:testCoreDebugUnitTest', ':app:testFullDebugUnitTest')
        if (-not $Quick) {
            $tasks += @(':app:lintCoreDebug', ':app:lintFullDebug',
                ':app:assembleCoreRelease', ':app:assembleFullRelease',
                ':app:licenseScan', ':app:releaseManifestCheck')
        }
        if ($Serial) { $tasks += ':app:assembleCoreDebug' }
        $gradleArgs = @('--no-daemon')
        if ($env:GITHUB_ACTIONS -eq 'true') {
            # Leave room for the Kotlin compiler alongside Gradle and the test JVMs.
            if (-not ($IsLinux -or $IsMacOS)) { $gradleArgs += '--max-workers=2' }
            $gradleArgs += '-Pkotlin.daemon.jvmargs=-Xmx4g'
        }
        $gradlew = if ($IsLinux -or $IsMacOS) {
            if (Test-Path './gradlew') { './gradlew' } else { 'gradle' }
        } else {
            '.\gradlew.bat'
        }
        & $gradlew @gradleArgs @tasks
        if ($LASTEXITCODE) { throw 'Player Gradle verification failed.' }
        if ($Serial) {
            adb -s $Serial install -r app/build/outputs/apk/core/debug/app-core-debug.apk
            if ($LASTEXITCODE) { throw 'Core debug install failed.' }
            uv run --no-project --python 3.13 python tools/player_smoke.py --serial $Serial --evidence
            if ($LASTEXITCODE) { throw 'Player UI verification failed. See player/build/smoke.' }
        } else {
            Write-Host 'Player UI skipped. Supply -Serial for a dedicated emulator.'
        }
        return
    }

    if ($Project -eq 'desktop') {
        npm.cmd run check
        if ($LASTEXITCODE) { throw 'Desktop type check failed.' }
        npm.cmd test
        if ($LASTEXITCODE) { throw 'Desktop frontend tests failed.' }
        if ($Quick) {
            Write-Host 'Quick check only. Skipping desktop builds, Rust tests, and Chromium.'
            return
        }
        npm.cmd run build
        if ($LASTEXITCODE) { throw 'Desktop frontend build failed.' }
        cargo build --manifest-path ../Cargo.toml --locked -p scribe-app
        if ($LASTEXITCODE) { throw 'Desktop Rust build failed.' }
        cargo test --manifest-path ../Cargo.toml --locked -p scribe-app -p scribe-host
        if ($LASTEXITCODE) { throw 'Desktop Rust tests failed.' }
        .\node_modules\.bin\playwright.cmd test --workers=4
        if ($LASTEXITCODE) { throw 'Desktop UI tests failed. See scribe-rs/scribe-app/playwright-report.' }
        return
    }

    if ($env:GITHUB_ACTIONS -eq 'true' -and -not $Quick) {
        # Golden fixtures compare encoded bytes, so use the same binaries as the release helper.
        $tools = Join-Path $env:RUNNER_TEMP 'scribe-tools'
        $ffmpegCache = if ($env:SCRIBE_FFMPEG_CACHE) { $env:SCRIBE_FFMPEG_CACHE } else { $env:RUNNER_TEMP }
        New-Item -ItemType Directory -Force -Path $ffmpegCache | Out-Null
        uv run --locked --extra ui python dev/package_helper.py --ffmpeg-only --out $tools --cache-dir $ffmpegCache
        if ($LASTEXITCODE) { throw 'Could not prepare the release FFmpeg tools.' }
        $env:PATH = (Join-Path $tools 'ffmpeg') + [IO.Path]::PathSeparator + $env:PATH
    }
    foreach ($tool in 'uv', 'ffmpeg', 'ffprobe') {
        Get-Command $tool -CommandType Application -ErrorAction Stop | Out-Null
    }
    if (-not (Test-Path '../spec/fixtures/valid-bundle/manifest.json' -PathType Leaf)) {
        throw 'Missing spec/fixtures/valid-bundle/manifest.json. Check out the shared fixtures.'
    }

    if (-not $Shard -or $shardIndex -eq 1) {
        uv run --locked --extra ui ruff check --select E9,F63,F7,F82 .
        if ($LASTEXITCODE) { throw 'Scribe lint failed.' }
    }

    $tests = @()
    if ($Quick) {
        Write-Host 'Quick check only. Skipping the wheel build and the rest of the suite.'
        $tests = @('tests/test_architecture.py', 'tests/test_build.py', 'tests/test_validate.py')
    } else {
        if (-not $Shard -or $shardIndex -eq 1) {
            uv build --wheel --out-dir (Join-Path ([IO.Path]::GetTempPath()) 'auloud-wheels')
            if ($LASTEXITCODE) { throw 'Scribe wheel build failed.' }
        }
        if ($Shard) {
            $root = (Get-Location).Path.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
            $allTests = @(Get-ChildItem -Path tests -Recurse -File -Filter 'test_*.py' |
                Sort-Object FullName |
                ForEach-Object { $_.FullName.Substring($root.Length) })
            $tests = @(for ($i = 0; $i -lt $allTests.Count; $i++) {
                if (($i % $shardTotal) -eq ($shardIndex - 1)) { $allTests[$i] }
            })
            if ($tests.Count -eq 0) { throw "Shard $Shard matched no test files." }
            Write-Host "Running Scribe shard $Shard ($($tests.Count) of $($allTests.Count) test files)."
        }
    }
    uv run --locked --extra ui pytest -rsf @tests
    if ($LASTEXITCODE) { throw 'Scribe tests failed. See pytest output above.' }
} finally {
    Pop-Location
}
