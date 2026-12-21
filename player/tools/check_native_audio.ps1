$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $config = 'app/build/generated/source/buildConfig/core/debug/app/auloud/player/BuildConfig.java'
    foreach ($case in 'absent', 'bare', 'true', 'false', 'invalid') {
        $arguments = @(':app:generateCoreDebugBuildConfig', '--console=plain')
        if ($case -eq 'bare') {
            $arguments += '-PauloudNativeAudio'
        } elseif ($case -ne 'absent') {
            $arguments += "-PauloudNativeAudio=$case"
        }
        $ErrorActionPreference = 'Continue'
        $output = & .\gradlew.bat @arguments 2>&1
        $ErrorActionPreference = 'Stop'
        if ($case -eq 'invalid') {
            if (!$LASTEXITCODE -or !($output -match 'auloudNativeAudio expects')) {
                throw "Unexpected invalid flag result. $output"
            }
            continue
        }
        if ($LASTEXITCODE) { throw "$case failed. $output" }
        $expected = if ($case -in 'bare', 'true') { 'true' } else { 'false' }
        if (!(Select-String -Path $config -SimpleMatch "NATIVE_AUDIO = $expected;")) {
            throw "Expected $case to generate NATIVE_AUDIO = $expected"
        }
        Write-Output "$case passed"
    }
} finally {
    Pop-Location
}
