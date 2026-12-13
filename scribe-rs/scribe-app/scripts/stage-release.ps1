param(
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-fA-F]{64}$')][string]$SignerSha256,
    [Parameter(Mandatory)][string]$Destination,
    [string]$ApkSigner = "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat"
)

$ErrorActionPreference = 'Stop'
$app = Split-Path -Parent $PSScriptRoot
$repo = (Resolve-Path (Join-Path $app '../..')).Path
$version = (Get-Content -LiteralPath (Join-Path $app 'package.json') -Raw | ConvertFrom-Json).version
$installer = Join-Path $repo "scribe-rs/target/release/bundle/nsis/Auloud Scribe_$($version)_x64-setup.exe"
$licenses = Join-Path $app 'src-tauri/resources/licenses'
$assets = [ordered]@{
    "Auloud-Scribe-$version-x64-setup.exe" = $installer
    'Scribe-LICENSE.txt' = Join-Path $repo 'scribe/LICENSE'
    'Player-core-LICENSE.txt' = Join-Path $repo 'player/LICENSE'
    'Player-core-NOTICE.txt' = Join-Path $repo 'player/NOTICE'
    'Player-full-LICENSE.txt' = Join-Path $repo 'player/LICENSE.full'
    'Player-full-NOTICE.txt' = Join-Path $repo 'player/NOTICE.full'
}

$playerVersion = $null
foreach ($flavor in 'core', 'full') {
    $build = Join-Path $repo "player/app/build/outputs/apk/$flavor/release"
    $metadata = Get-Content -LiteralPath (Join-Path $build 'output-metadata.json') -Raw | ConvertFrom-Json
    $apk = "app-$flavor-release.apk"
    $entry = $metadata.elements[0]
    if ($metadata.applicationId -ne 'app.auloud.player' -or $metadata.variantName -ne "$($flavor)Release" -or
        $metadata.elements.Count -ne 1 -or $entry.outputFile -ne $apk -or
        $entry.versionName -notmatch '^\d+\.\d+\.\d+([.-][a-zA-Z0-9.-]+)?$' -or !$entry.versionCode) {
        throw "Unexpected Player $flavor release metadata."
    }
    if ($playerVersion -and ($playerVersion -ne $entry.versionName -or $playerCode -ne $entry.versionCode)) {
        throw 'The two APK versions must match.'
    }
    $playerVersion = $entry.versionName
    $playerCode = $entry.versionCode
    $assets["Auloud-Player-$playerVersion-$flavor.apk"] = Join-Path $build $apk
}
foreach ($file in @($assets.Values) + @((Join-Path $licenses 'MANIFEST.sha256'))) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf) -or !(Get-Item -LiteralPath $file).Length) {
        throw "Missing or empty release file $file"
    }
}

$stage = (New-Item -ItemType Directory -Path $Destination).FullName
foreach ($name in $assets.Keys) {
    $target = Join-Path $stage $name
    Copy-Item -LiteralPath $assets[$name] -Destination $target
    if ($name.EndsWith('.apk')) {
        $report = @(& $ApkSigner verify --print-certs $target)
        if ($LASTEXITCODE -ne 0) { throw "Signature verification failed for $name" }
        $signers = @($report -match '^Signer #\d+ certificate SHA-256 digest:')
        if ($signers.Count -ne 1 -or $signers[0] -notmatch "^Signer #1 certificate SHA-256 digest: $SignerSha256$" -or
            $report -match 'certificate DN: .*CN=Android Debug') {
            throw "Unexpected signer for $name. Check the release key."
        }
    }
}
Compress-Archive -LiteralPath $licenses -DestinationPath (Join-Path $stage 'Scribe-licenses.zip')
$files = Get-ChildItem -LiteralPath $stage -File | Sort-Object Name
$sums = foreach ($file in $files) {
    $hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($file.Name)"
}
$sums | Set-Content -Encoding ascii -LiteralPath (Join-Path $stage 'SHA256SUMS.txt')
Write-Output "Staged Scribe $version and Player $playerVersion ($playerCode) in $stage"
