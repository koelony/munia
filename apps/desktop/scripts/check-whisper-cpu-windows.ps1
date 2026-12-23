# Fail when the whisper.cpp libraries linked into munia.exe need more than the portable CPU
# baseline (GGML_NATIVE=OFF: AVX2, FMA, F16C and BMI2). It reads the static libraries because
# munia.exe also holds ONNX Runtime, whose AVX-512 code runs only after a CPU check.
param(
    [Parameter(Mandatory)][string]$TargetDir,
    [string]$Target = 'x86_64-pc-windows-msvc'
)
$ErrorActionPreference = 'Stop'
if (-not (Get-Command dumpbin.exe -ErrorAction SilentlyContinue)) {
    throw 'dumpbin.exe not found. Use a Visual Studio x64 developer shell.'
}
$fix = "Run 'cargo clean --release --target $Target -p whisper-rs-sys' and build again."
# Cargo's folder is build\whisper-rs-sys-<hash>\out or build\whisper-rs-sys\<hash>\out.
$build = Join-Path $TargetDir "$Target\release\build"
$caches = @(Get-ChildItem -Path "$build\whisper-rs-sys*\out\build\CMakeCache.txt", "$build\whisper-rs-sys*\*\out\build\CMakeCache.txt")
if (-not $caches) { throw 'No whisper.cpp release build found.' }
$listing = Join-Path ([IO.Path]::GetTempPath()) "whisper-$([guid]::NewGuid()).asm"
try {
    foreach ($cache in $caches) {
        $out = $cache.Directory.Parent.FullName
        # Cargo does not rerun the whisper.cpp build when GGML_NATIVE changes, so a reused target
        # directory can still hold libraries tuned for this machine.
        if (-not (Select-String -LiteralPath $cache.FullName -Pattern '^GGML_NATIVE:\w+=OFF$' -Quiet)) {
            throw "whisper.cpp was built for this machine's CPU. $fix"
        }
        $libraries = @(Get-ChildItem -Path "$out\lib\*.lib")
        if ($libraries.Name -notcontains 'ggml-cpu.lib') { throw "ggml-cpu.lib not found in $out\lib." }
        foreach ($library in $libraries) {
            & dumpbin.exe /nologo /disasm:nobytes "/out:$listing" $library.FullName
            if ($LASTEXITCODE -ne 0) { throw "dumpbin failed for $($library.Name)." }
            $avx512 = @(Select-String -LiteralPath $listing -Pattern '\bzmm\d').Count
            if ($avx512) { throw "$($library.Name) has $avx512 AVX-512 instructions. $fix" }
            Write-Output "$($library.Name): no AVX-512 (zmm) instructions"
        }
    }
} finally {
    Remove-Item -LiteralPath $listing -ErrorAction SilentlyContinue
}
