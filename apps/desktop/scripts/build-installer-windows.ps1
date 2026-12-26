# Package the same checked runtime and notices as the portable distribution.
param(
    [switch]$CloudProduction,
    # Set by sign-windows.ps1: pack the munia.exe of the ZIP without compiling, and hand the files to
    # windows-sign-hook.ps1. The installer goes to $SignFolder.
    [ValidateSet('', 'Capture', 'Replace')][string]$SignStep = '',
    [string]$SignFolder = ''
)
$ErrorActionPreference = 'Stop'
$target = 'x86_64-pc-windows-msvc'
$env:GGML_NATIVE = 'OFF' # portable CPU code, as in build-portable-windows.ps1
$version = (Get-Content -Raw package.json | ConvertFrom-Json).version
$out = Join-Path $env:CARGO_TARGET_DIR 'portable'
$stage = 'src-tauri/installer-stage'
New-Item -ItemType Directory $stage -ErrorAction Stop | Out-Null
try {
    Expand-Archive (Join-Path $out "Munia-$version-windows-x64.zip") $stage
    $resources = @{}
    foreach ($file in Get-ChildItem "$stage/Munia/*" -File -Exclude munia.exe, munia-portable.txt) {
        $resources["installer-stage/Munia/$($file.Name)"] = $file.Name
    }
    Set-Content "$stage/munia-nsis-install.txt" "Munia NSIS installation"
    $resources["installer-stage/munia-nsis-install.txt"] = "munia-nsis-install.txt"
    $config = @{ bundle = @{ active = $true; createUpdaterArtifacts = !$SignStep; resources = $resources } }
    if ($SignStep) {
        $hook = Join-Path $PSScriptRoot 'windows-sign-hook.ps1'
        $config.bundle.windows = @{ signCommand = @{
            cmd = 'pwsh'
            args = @('-NoProfile', '-File', $hook, '-Step', $SignStep, '-Folder', $SignFolder, '-File', '%1')
        } }
    }
    $config | ConvertTo-Json -Depth 5 | Set-Content "$stage/config.json"
    $setup = Join-Path $env:CARGO_TARGET_DIR "$target/release/bundle/nsis/Munia_${version}_x64-setup.exe"
    if ($SignStep) {
        $release = Join-Path $env:CARGO_TARGET_DIR "$target/release"
        New-Item -ItemType Directory $release -Force | Out-Null
        Copy-Item -LiteralPath "$stage/Munia/munia.exe" -Destination $release -Force
        & npm.cmd run tauri -- bundle --target $target --bundles nsis --config "$stage/config.json"
        if ($LASTEXITCODE -ne 0) { throw 'NSIS packaging failed.' }
        Copy-Item -LiteralPath $setup -Destination $SignFolder -Force
        return
    }
    if ($CloudProduction) {
        if ([string]::IsNullOrWhiteSpace($env:KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION)) {
            throw 'The KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION repository variable is missing (docs/releasing.md, Build configuration and signing inventory).'
        }
        & npm.cmd run tauri -- build --target $target --bundles nsis --config src-tauri/tauri.windows-production.conf.json --config "$stage/config.json"
    } else {
        & npm.cmd run tauri -- build --target $target --bundles nsis --config "$stage/config.json"
    }
    if ($LASTEXITCODE -ne 0) { throw 'NSIS build failed.' }
    & (Join-Path $PSScriptRoot 'check-whisper-cpu-windows.ps1') -TargetDir $env:CARGO_TARGET_DIR -Target $target
    Copy-Item -LiteralPath $setup, "$setup.sig" -Destination $out
} finally {
    Remove-Item $stage -Recurse -Force
}
