# Building the Windows desktop app

This builds an unsigned portable ZIP of Munia for Windows 10/11 x64.

**Smart App Control** on Windows 11 can block unsigned programs, including your own build, and has no
exception for a single app. Build and test on a device where it is off. Turning it off lowers protection
for every app on the device. Recent Windows versions can
[turn it back on without a reinstall](https://support.microsoft.com/en-us/topic/smart-app-control-frequently-asked-questions-285ea03d-fa88-4d56-882e-6698afdb7003).
[Windows code signing](windows-code-signing.md) covers how releases will be signed.

## Build on Windows

Use Node.js 24, Git for Windows with Git Bash, stable x64 Rust (MSVC), Visual Studio 2022 with
Desktop development with C++, CMake, LLVM/libclang and the x64 Vulkan SDK (headers, import library and
`glslc`). Open a Visual Studio x64 developer PowerShell with those tools on `PATH` and
`VULKAN_SDK` set to the SDK directory.

From the repository root:

```powershell
cd apps/desktop
npm ci
./scripts/build-portable-windows.ps1
```

The script writes `Munia-<version>-windows-x64.zip` under the Cargo target directory's
`portable` folder. Extract the entire `Munia` folder before running `munia.exe`. Keep the
llama-server files next to it. The machine needs the Microsoft Edge WebView2 Runtime, the x64
Visual C++ runtime, and the Vulkan loader supplied by a compatible graphics driver. Selecting
CPU in Settings changes where inference runs.
On a fresh Windows profile, launch at login is opt-in.

### Where the app keeps its files

The ZIP and the installer hold the same `munia.exe`. The files next to it decide where it keeps
its data (`src-tauri/src/data_location.rs`):

| Next to `munia.exe` | Data |
| --- | --- |
| `munia-nsis-install.txt`, from the installer | `%APPDATA%` and `%LOCALAPPDATA%`, even when a ZIP was unpacked over it |
| `munia-portable.txt`, from the ZIP, or a `userdata` folder | `userdata` |
| Neither (a development build) | `%APPDATA%` and `%LOCALAPPDATA%` |

Test a ZIP on a device or Windows account where Munia has no data:

```powershell
./scripts/check-portable-windows.ps1 -Archive <path to the ZIP>
```

It checks the contents, a first start, copying earlier data, an update and a read-only folder.
The Windows workflow runs it on every ZIP it builds.
[Portable Munia on Windows](guides/portable-windows.md) describes this for users.

Use a short absolute `CARGO_TARGET_DIR` if MSBuild hits the Windows path length limit. With Ninja
available in the x64 developer shell, setting `CMAKE_GENERATOR=Ninja` avoids the nested MSBuild
project paths. Set `LIBCLANG_PATH` to the folder containing `libclang.dll` if bindgen cannot find
it. Whisper's bindings must be generated for the Windows ABI.

For MinGW development builds, `MUNIA_WIN_VULKAN_SDK` can point to a Vulkan SDK with `include/`
headers and a GNU `lib/libvulkan.dll.a` import library. CMake finds `glslc` on `PATH` or uses the
compiler supplied through `MUNIA_WIN_GLSLC`. The portable package uses MSVC.

### CPU baseline

The package runs on x64 CPUs with AVX2, FMA, F16C and BMI2 (Intel Haswell, AMD Zen and later),
which is whisper.cpp's own portable default. By default its build tunes the code for the CPU of the
build machine, and a build made on a CPU with AVX-512 crashes on one without it. The packaging
scripts and CI therefore set `GGML_NATIVE=OFF`, which `whisper-rs-sys` passes to CMake.

Cargo does not rebuild whisper.cpp when only that variable changes. In a target directory you
used before, run this once from `apps/desktop/src-tauri`:

```powershell
cargo clean --release --target x86_64-pc-windows-msvc -p whisper-rs-sys
```

`scripts/check-whisper-cpu-windows.ps1` runs after packaging and fails when the whisper.cpp
libraries were built for the build machine or contain AVX-512 (`zmm`) instructions. It does not
read `munia.exe`, because the ONNX Runtime library inside it has AVX-512 kernels that run only
when the CPU supports them.

## Test

From `apps/desktop`, run `npm run build` and `npm test`. Then run the Rust checks from
`apps/desktop/src-tauri`:

```powershell
cargo fmt --check
cargo test --locked --target x86_64-pc-windows-msvc --lib -- --test-threads=1
```

For a debug run with local AI, use Git Bash from `apps/desktop` to run
`bash scripts/fetch-llama-server-windows.sh` first. It stages the verified runtime under
`src-tauri/binaries/win-vulkan-x64`. You can also reuse the pinned archive by setting
`MUNIA_LLAMA_ZIP_CACHE` to its path.

### Publisher shown by Windows

The base Tauri bundle configuration sets the metadata publisher to Koelony. The
executable's CompanyName and the installer's publisher metadata inherit it. The
executable's ProductName and FileDescription follow the bundle product name
(Munia or Munia Dev), and LegalCopyright identifies Koelony. A Windows trust
prompt determines its verified publisher from the Authenticode signature. An
unsigned installer may still show Unknown publisher. The profile identifier and
Credential Manager service used by existing Windows installs stay the same.
See [Tauri publisher metadata](https://v2.tauri.app/distribute/microsoft-store/)
and [how Windows checks the signature for UAC prompts](https://learn.microsoft.com/en-us/windows/security/application-security/application-control/user-account-control/how-it-works).
