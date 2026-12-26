# Tauri's bundler runs this for every file it would sign (bundle.windows.signCommand, set by
# build-installer-windows.ps1). SignPath signs GitHub artifacts, not single files on the build
# machine, so the installer is packed twice: Capture copies Munia's own files out, and Replace
# puts their signed copies in.
param(
    [Parameter(Mandatory)][ValidateSet('Capture', 'Replace')][string]$Step,
    [Parameter(Mandatory)][string]$Folder,
    [Parameter(Mandatory)][string]$File
)
$ErrorActionPreference = 'Stop'
$name = Split-Path -Leaf $File
if ([IO.Path]::GetExtension($name) -in '.exe', '.dll') {
    # The other DLLs and programs come from upstream projects, whose files we may not sign. The
    # setup program is signed later, in its own request.
    if ($name -ne 'munia.exe') { return }
} else {
    $name = 'uninstall.exe' # makensis hands over the uninstaller as a temporary file
}
$unsigned = Join-Path $Folder "unsigned/installer/$name"
if ($Step -eq 'Capture') {
    New-Item -ItemType Directory (Split-Path -Parent $unsigned) -Force | Out-Null
    Copy-Item -LiteralPath $File -Destination $unsigned
    return
}
if ((Get-FileHash -LiteralPath $File).Hash -ne (Get-FileHash -LiteralPath $unsigned).Hash) {
    throw "$name differs from the copy that was signed."
}
Copy-Item -LiteralPath (Join-Path $Folder "signed/installer/$name") -Destination $File -Force
Add-Content -LiteralPath (Join-Path $Folder 'replaced.txt') $name
