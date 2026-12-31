$ErrorActionPreference = 'Stop'

try {
    $raw = [Console]::In.ReadToEnd()
    if ($raw) {
        $event = $raw | ConvertFrom-Json
        if ($event.hookEventName -eq 'Stop' -and $event.fullyIdle -eq $true -and
            $event.continuationActive -ne $true
        ) {
            $bridge = Join-Path $PSScriptRoot 'notify-echo-muse.ps1'
            & $bridge -Source agy -Message 'agyの作業が終了しました' -ViaMuse *> $null
        }
    }
} catch {
    # Notifications must not interrupt the Antigravity session.
}

[Console]::Out.WriteLine('{}')
exit 0
