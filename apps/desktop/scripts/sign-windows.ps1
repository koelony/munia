# Authenticode signing of a Windows release with SignPath (docs/windows-code-signing.md). The
# Release workflow runs the steps in order and sends the files to SignPath between them:
#   Prepare  collects munia.exe and the uninstaller in signing/unsigned
#   Package  packs the ZIP and the installer from the copies in signing/signed
#   Finish   takes the installer from signing/setup-signed and makes its updater signature
# It expects the unsigned ZIP of the same version in the Cargo target directory's portable folder.
param(
    [Parameter(Mandatory)][ValidateSet('Prepare', 'Package', 'Finish')][string]$Step,
    # SignPath's test certificate isn't trusted by Windows. Never use this for a published release.
    [switch]$AllowTestCertificate
)
$ErrorActionPreference = 'Stop'
$version = (Get-Content -Raw package.json | ConvertFrom-Json).version
$portable = Join-Path $env:CARGO_TARGET_DIR 'portable'
$signing = Join-Path $env:CARGO_TARGET_DIR 'signing'
$zip = Join-Path $portable "Munia-$version-windows-x64.zip"
$setup = "Munia_${version}_x64-setup.exe"
$buildInstaller = Join-Path $PSScriptRoot 'build-installer-windows.ps1'

function Assert-Signed([string]$File) {
    $signature = Get-AuthenticodeSignature -LiteralPath $File
    $accepted = @('Valid')
    if ($AllowTestCertificate) { $accepted += 'UnknownError', 'NotTrusted' }
    if (!$signature.SignerCertificate -or $signature.Status -notin $accepted) {
        throw "$(Split-Path -Leaf $File) has no valid signature: $($signature.Status)."
    }
    if (!$signature.TimeStamperCertificate) { throw "$(Split-Path -Leaf $File) has no timestamp." }
    Write-Output "$(Split-Path -Leaf $File): signed by $($signature.SignerCertificate.Subject)"
}

switch ($Step) {
    'Prepare' {
        New-Item -ItemType Directory $signing -ErrorAction Stop | Out-Null
        $expanded = Join-Path $signing 'expanded'
        Expand-Archive -LiteralPath $zip -DestinationPath $expanded
        New-Item -ItemType Directory (Join-Path $signing 'unsigned/portable') -Force | Out-Null
        Copy-Item -LiteralPath (Join-Path $expanded 'Munia/munia.exe') -Destination (Join-Path $signing 'unsigned/portable')
        & $buildInstaller -SignStep Capture -SignFolder $signing
        foreach ($name in 'munia.exe', 'uninstall.exe') {
            if (!(Test-Path (Join-Path $signing "unsigned/installer/$name"))) { throw "The installer build did not hand over $name." }
        }
    }
    'Package' {
        foreach ($file in 'portable/munia.exe', 'installer/munia.exe', 'installer/uninstall.exe') {
            Assert-Signed (Join-Path $signing "signed/$file")
        }
        # The installer first: it starts from the unsigned munia.exe in the ZIP, as in Prepare.
        & $buildInstaller -SignStep Replace -SignFolder $signing
        $replaced = @(Get-Content (Join-Path $signing 'replaced.txt') | Sort-Object) -join ' '
        if ($replaced -ne 'munia.exe uninstall.exe') { throw "The installer took these signed files: $replaced." }
        New-Item -ItemType Directory (Join-Path $signing 'setup-unsigned') | Out-Null
        Move-Item -LiteralPath (Join-Path $signing $setup) -Destination (Join-Path $signing 'setup-unsigned')

        $expanded = Join-Path $signing 'expanded/Munia'
        Copy-Item -LiteralPath (Join-Path $signing 'signed/portable/munia.exe') -Destination $expanded -Force
        Compress-Archive -LiteralPath $expanded -DestinationPath $zip -Force
    }
    'Finish' {
        $signed = Join-Path $signing "setup-signed/$setup"
        Assert-Signed $signed
        # The updater checks this signature against the downloaded file, so it comes last.
        & npm.cmd run tauri -- signer sign --app-version $version $signed
        if ($LASTEXITCODE -ne 0) { throw 'Could not sign the update.' }
        Copy-Item -LiteralPath $signed, "$signed.sig" -Destination $portable -Force
    }
}
