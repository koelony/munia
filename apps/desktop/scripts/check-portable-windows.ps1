# Unpack a portable ZIP and check that Munia keeps its files in `userdata`: a first start, a
# start with data from an earlier version, an update, and a folder that can't be written.
# It starts the app, so it refuses to run where Munia already has data.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$Archive)

$ErrorActionPreference = 'Stop'
$roaming = Join-Path $env:APPDATA 'dev.koelony.munia'
$systemFolders = @(
    $roaming, (Join-Path $env:LOCALAPPDATA 'dev.koelony.munia'), (Join-Path $env:LOCALAPPDATA 'Munia')
)
foreach ($folder in $systemFolders) {
    if (Test-Path -LiteralPath $folder) { throw 'Munia already has data on this device. Use a clean one.' }
}
if (Get-Process munia -ErrorAction SilentlyContinue) { throw 'Quit Munia first.' }

Add-Type -Namespace Native -Name User32 -MemberDefinition @'
[DllImport("user32.dll", CharSet = CharSet.Unicode)]
public static extern IntPtr FindWindowW(string className, string title);
[DllImport("user32.dll")]
public static extern bool PostMessageW(IntPtr window, uint message, IntPtr wParam, IntPtr lParam);
[DllImport("user32.dll", CharSet = CharSet.Unicode)]
public static extern uint GetDlgItemTextW(IntPtr dialog, int item, System.Text.StringBuilder text, int length);
'@

function Assert($Condition, [string]$Message) {
    if (!$Condition) { throw "Failed: $Message" }
    Write-Host "ok: $Message"
}
function Wait-Until([scriptblock]$Condition, [string]$Message, [int]$Seconds = 40) {
    $until = (Get-Date).AddSeconds($Seconds)
    while (!(& $Condition)) {
        if ((Get-Date) -gt $until) { throw "Timed out: $Message" }
        Start-Sleep -Milliseconds 200
    }
    Write-Host "ok: $Message"
}
function Find-Dialog { [Native.User32]::FindWindowW('#32770', 'Munia') }
function Get-DialogText {
    $text = [Text.StringBuilder]::new(2048)
    $null = [Native.User32]::GetDlgItemTextW((Find-Dialog), 0xFFFF, $text, $text.Capacity) # the message
    $text.ToString()
}
function Start-Munia {
    $process = Start-Process -FilePath (Join-Path $app 'munia.exe') -PassThru
    $null = $process.Handle # keeps the exit code readable
    $process
}
function Stop-Munia($Process) {
    if (!$Process.HasExited) { & taskkill.exe /PID $Process.Id /T /F | Out-Null }
    $Process.WaitForExit()
}
function Test-Started {
    $log = Join-Path $userdata 'Logs\munia.log'
    (Test-Path $log) -and (Select-String -LiteralPath $log -SimpleMatch 'Munia started' -Quiet) -and
        (Test-Path (Join-Path $userdata 'WebView2\EBWebView'))
}
function Assert-SystemFoldersUnused {
    Assert (!($systemFolders | Where-Object { Test-Path -LiteralPath $_ })) 'nothing in AppData'
}
function Get-Hashes([string]$Folder) {
    (Get-ChildItem -LiteralPath $Folder -Recurse -File | Sort-Object FullName |
        ForEach-Object { "$($_.FullName.Substring($Folder.Length)) $((Get-FileHash -LiteralPath $_.FullName).Hash)" }) -join "`n"
}

$work = Join-Path ([IO.Path]::GetTempPath()) "munia portable $([guid]::NewGuid())"
$app = Join-Path $work 'Munia'
$userdata = Join-Path $app 'userdata'
$process = $null
try {
    Write-Host '== Layout'
    Expand-Archive -LiteralPath $Archive -DestinationPath $work
    foreach ($name in 'munia.exe', 'munia-portable.txt', 'llama-server.exe', 'LICENSE') {
        Assert (Test-Path -LiteralPath (Join-Path $app $name) -PathType Leaf) "contains $name"
    }
    Assert (!(Test-Path (Join-Path $app 'munia-nsis-install.txt'))) 'has no installer marker'
    Assert (!(Test-Path $userdata)) 'has no userdata, so an update cannot replace it'

    Write-Host '== First start'
    $process = Start-Munia
    Wait-Until { Test-Started } 'starts with its log and browser profile in userdata'
    Assert (Test-Path (Join-Path $userdata 'data\munia.db')) 'the dictionary is in userdata'
    Stop-Munia $process
    Assert-SystemFoldersUnused

    Write-Host '== Update'
    Set-Content -LiteralPath (Join-Path $userdata 'data\kept.txt') 'kept'
    Expand-Archive -LiteralPath $Archive -DestinationPath $work -Force
    Assert (Test-Path (Join-Path $userdata 'data\kept.txt')) 'a new ZIP leaves userdata alone'

    Write-Host '== Data from an earlier version'
    Remove-Item -LiteralPath $userdata -Recurse -Force
    $null = New-Item -ItemType Directory (Join-Path $roaming 'models')
    Set-Content -LiteralPath (Join-Path $roaming 'settings.json') '{"onboarding_completed":true,"check":"earlier","app_config":{"ui_language":"de"}}'
    [IO.File]::WriteAllBytes((Join-Path $roaming 'models\check.bin'), [byte[]]::new(20MB))
    $before = Get-Hashes $roaming
    $process = Start-Munia
    Wait-Until { (Find-Dialog) -ne [IntPtr]::Zero } 'asks before copying'
    Assert ((Get-DialogText) -match 'Einstellungen und Modelle') 'asks in the language of the earlier settings'
    Assert (!(Test-Path (Join-Path $userdata 'data'))) 'copies nothing before the answer'
    $yes = 6
    $null = [Native.User32]::PostMessageW((Find-Dialog), 0x111, [IntPtr]$yes, [IntPtr]::Zero) # WM_COMMAND
    Wait-Until { Test-Started } 'starts after copying'
    Assert (Select-String -LiteralPath (Join-Path $userdata 'data\settings.json') -SimpleMatch 'earlier' -Quiet) 'the settings are copied'
    Assert ((Get-Item (Join-Path $userdata 'data\models\check.bin')).Length -eq 20MB) 'the models are copied'
    Stop-Munia $process
    Assert ((Get-Hashes $roaming) -eq $before) 'the originals are unchanged'
    Remove-Item -LiteralPath $roaming -Recurse -Force
    Assert-SystemFoldersUnused

    Write-Host '== Read-only folder'
    Remove-Item -LiteralPath $userdata -Recurse -Force
    $user = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    & icacls.exe $app /deny "*${user}:(WD,AD)" | Out-Null
    if ($LASTEXITCODE) { throw 'Could not make the folder read-only.' }
    $process = Start-Munia
    Wait-Until { (Find-Dialog) -ne [IntPtr]::Zero } 'shows an error'
    Assert ((Get-DialogText) -match 'userdata') 'the error names the folder'
    $null = [Native.User32]::PostMessageW((Find-Dialog), 0x10, [IntPtr]::Zero, [IntPtr]::Zero) # WM_CLOSE
    Wait-Until { $process.HasExited } 'closes after the error'
    Assert ($process.ExitCode -eq 1) 'reports a failure'
    Assert-SystemFoldersUnused
} catch {
    $log = Join-Path $userdata 'Logs\munia.log'
    if (Test-Path $log) { Get-Content -LiteralPath $log -Tail 40 | Write-Host }
    throw
} finally {
    if ($process) { Stop-Munia $process }
    # The checks above stop if these existed before, so everything in them comes from this run.
    if (Test-Path $app) { & icacls.exe $app /reset | Out-Null }
    foreach ($folder in @($work) + $systemFolders) {
        Remove-Item -LiteralPath $folder -Recurse -Force -ErrorAction SilentlyContinue
    }
}
$global:LASTEXITCODE = 0
