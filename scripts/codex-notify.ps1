param(
    [string]$ForwardCommand,
    [string[]]$ForwardArgument = @(),
    [string]$Serial
)

$ErrorActionPreference = 'Stop'

function Invoke-PreviousCodexNotification {
    if (-not $ForwardCommand -or -not (Test-Path -LiteralPath $ForwardCommand -PathType Leaf)) {
        return
    }
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $ForwardCommand
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    foreach ($argument in $ForwardArgument) {
        $startInfo.ArgumentList.Add($argument)
    }
    $process = [System.Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if ($process.Start()) {
            [void]$process.WaitForExit(3000)
        }
    } finally {
        $process.Dispose()
    }
}

try {
    $raw = [Console]::In.ReadToEnd()
    if (-not $raw) { exit 0 }
    $event = $raw | ConvertFrom-Json
    if ($event.type -ne 'agent-turn-complete') { exit 0 }
    Invoke-PreviousCodexNotification
    $bridge = Join-Path $PSScriptRoot 'notify-echo-muse.ps1'
    & $bridge -Source Codex -Message 'Codexのターンが完了しました' -Serial $Serial -ViaMuse *> $null
} catch {
    # Notifications must not interrupt the Codex session.
}
exit 0
