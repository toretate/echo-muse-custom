param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$AgyArgument
)

$agyCommand = Get-Command agy.exe -ErrorAction SilentlyContinue
if (-not $agyCommand) {
    throw 'agy.exe was not found in PATH.'
}

& $agyCommand.Source @AgyArgument
$agyExitCode = $LASTEXITCODE

try {
    $bridge = Join-Path $PSScriptRoot 'notify-echo-muse.ps1'
    & $bridge -Source agy -Message 'agyの作業が終了しました' -ViaMuse *> $null
} catch {
    # Keep the original Antigravity exit code.
}

exit $agyExitCode
