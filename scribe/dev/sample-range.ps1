param([int]$AppId, [string]$Install, [string]$OutputPath)
$ErrorActionPreference = "Stop"
$app = Get-Process -Id $AppId
$prefix = $Install.TrimEnd('\') + '\'
$gpu = Get-Command nvidia-smi.exe -ErrorAction SilentlyContinue
while (!$app.HasExited) {
    $processes = Get-Process -Name python,scribe-app,scribe-orchestrator,ffmpeg,ffprobe -ErrorAction SilentlyContinue |
        Where-Object {
            $path = $_.Path
            $path -and $path.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)
        }
    $ram = ($processes | Measure-Object WorkingSet64 -Sum).Sum
    $vram = if ($gpu) { & $gpu -i 0 --query-gpu=memory.used --format=csv,noheader,nounits }
    $ticks = [Diagnostics.Stopwatch]::GetTimestamp()
    "$ticks,$([Diagnostics.Stopwatch]::Frequency),$ram,$vram" | Add-Content -LiteralPath $OutputPath -Encoding ascii
    Start-Sleep -Milliseconds 300
}
