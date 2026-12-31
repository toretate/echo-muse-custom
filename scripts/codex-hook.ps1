param([string]$Serial)

$ErrorActionPreference = 'Stop'

try {
    $raw = [Console]::In.ReadToEnd()
    if ($raw) {
        $event = $raw | ConvertFrom-Json
        $message = switch ($event.hook_event_name) {
            'PermissionRequest' { 'Codexの承認待ちです'; break }
            'Stop' { 'Codexのターンが完了しました'; break }
            'SubagentStop' { 'Codexのサブタスクが完了しました'; break }
            'SessionEnd' { 'Codexのセッションが終了しました'; break }
            default { $null }
        }
        if ($message) {
            $bridge = Join-Path $PSScriptRoot 'notify-echo-muse.ps1'
            & $bridge -Source Codex -Message $message -Serial $Serial -ViaMuse *> $null
        }
    }
} catch {
    # Notifications must not change Codex hook decisions.
}

[Console]::Out.WriteLine('{}')
exit 0
