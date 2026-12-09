param(
    [string]$Profile = "stable",
    [switch]$Apply,
    [switch]$Replace,
    [switch]$SkipCredentials,
    [string]$Roaming,
    [string]$Local
)
$ErrorActionPreference = "Stop"
$script = Join-Path $PSScriptRoot "migrate.py"
$cli = @($script, "--platform", "windows", "--profile", $Profile)
if ($Apply) { $cli += "--apply" }
if ($Replace) { $cli += "--replace" }
if ($SkipCredentials) { $cli += "--skip-credentials" }
if ($Roaming) { $cli += @("--roaming", $Roaming) }
if ($Local) { $cli += @("--local", $Local) }
if (Get-Command py -ErrorAction SilentlyContinue) {
    & py -3 @cli
} elseif (Get-Command python3 -ErrorAction SilentlyContinue) {
    & python3 @cli
} else {
    & python @cli
}
exit $LASTEXITCODE
