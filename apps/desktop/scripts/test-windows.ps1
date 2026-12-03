# Run the desktop Windows unit slice without starting Munia or registering OS hooks.
[CmdletBinding()]
param([switch]$Coverage, [string]$LlvmBin)

$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'Run on Windows with the MSVC toolchain.' }
$target = 'x86_64-pc-windows-msvc'
$filters = @(
    'commands::audio::tests', 'commands::permissions::win', 'windows_consent_store',
    'windows_meter', 'hotkey::listener::windows::', 'hotkey::listener::tests::windows_',
    'hotkey::tests::escape_', 'hotkey::tests::after_escape_', 'hotkey::tests::windows_',
    'hotkey_status_marks_conflicting_bindings', 'hotkey_binding_lists_reject_',
    'output::clipboard::', 'output::windows_focus::', 'output::windows_sendinput::',
    'output::windows_modifier_guard::', 'output::tests::windows_sendinput',
    'tray::', 'tests::auto_start_sync_', 'commands::translation::tests::',
    'cycle_translation_target_', 'switch_language_during_a_selection_translate'
)
Push-Location (Join-Path $PSScriptRoot '..\src-tauri')
try {
    if (!$Coverage) {
        & cargo test --locked --target $target --lib -- --test-threads=1 @filters
        if ($LASTEXITCODE) { throw 'Windows Rust tests failed.' }
        return
    }

    if (!$LlvmBin) { $LlvmBin = Join-Path (& rustc --print sysroot) "lib\rustlib\$target\bin" }
    $profdata = Join-Path $LlvmBin 'llvm-profdata.exe'
    $cov = Join-Path $LlvmBin 'llvm-cov.exe'
    if (!(Test-Path $cov)) { throw 'Install llvm-tools-preview with rustup.' }

    # Instrument only the app's library test binary. Dependencies keep their normal build.
    $artifacts = & cargo rustc --locked --target $target --profile test --lib --message-format=json-render-diagnostics -- -Cinstrument-coverage
    if ($LASTEXITCODE) { throw 'Could not build instrumented tests.' }
    $binary = @($artifacts | ForEach-Object { $_ | ConvertFrom-Json } | Where-Object {
        $_.reason -eq 'compiler-artifact' -and $_.target.name -eq 'oratype_lib' -and $_.profile.test -and $_.executable
    })
    if ($binary.Count -ne 1) { throw 'Expected one library test executable.' }
    $exe = $binary[0].executable

    $scratch = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
    $null = New-Item -ItemType Directory $scratch
    $previousProfile = $env:LLVM_PROFILE_FILE
    try {
        $env:LLVM_PROFILE_FILE = Join-Path $scratch 'tests.profraw'
        & $exe --test-threads=1 @filters
        if ($LASTEXITCODE) { throw 'Windows Rust tests failed.' }
        $profile = Join-Path $scratch 'tests.profdata'
        & $profdata merge -sparse $env:LLVM_PROFILE_FILE -o $profile
        if ($LASTEXITCODE) { throw 'Could not merge the Rust coverage profile.' }

        # Keep the same file set for before/after comparisons, including unexecuted OS calls.
        $sources = @(
            'src/audio/capture.rs', 'src/commands/audio.rs', 'src/commands/permissions.rs',
            'src/commands/translation.rs', 'src/hotkey/listener/windows.rs',
            'src/output/clipboard.rs', 'src/output/windows_focus.rs',
            'src/output/windows_sendinput.rs', 'src/tray.rs'
        )
        $dest = Join-Path $PSScriptRoot '..\coverage'
        $null = New-Item -ItemType Directory -Force $dest
        & $cov report $exe "-instr-profile=$profile" @sources | Tee-Object (Join-Path $dest 'rust-windows.txt')
        if ($LASTEXITCODE) { throw 'Could not report Rust coverage.' }
    } finally {
        $env:LLVM_PROFILE_FILE = $previousProfile
        Remove-Item -LiteralPath $scratch -Recurse -Force
    }
} finally {
    Pop-Location
}
