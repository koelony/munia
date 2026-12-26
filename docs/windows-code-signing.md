# Windows code signing

For maintainers. The public promises are in the [code signing policy](code-signing-policy.md).

**Signing is off.** The `sign-windows` job of the [Release workflow](../.github/workflows/release.yml)
is skipped until the repository variable `SIGNPATH_SIGNING_POLICY_SLUG` exists, and releases are built
as before. The packing steps have been tried on macOS with a throwaway certificate. They have not run
on Windows or with SignPath.

## What gets signed

| File | Built by | Signed |
|---|---|---|
| `munia.exe` in the ZIP and in the installer | This repository | Yes. The two differ: Tauri marks the installer's copy so the updater knows its package type |
| `uninstall.exe` | makensis, inside the installer | Yes |
| `Munia_X.Y.Z_x64-setup.exe` | makensis | Yes |
| `llama-server.exe`, `llama*.dll`, `mtmd.dll`, `ggml*.dll` | llama.cpp's official release | No. Upstream doesn't sign them |
| `libomp.dll` | LLVM, from the same release | No |
| `System.dll`, `nsDialogs.dll`, `StartMenu.dll`, `NSISdl.dll`, `nsis_tauri_utils.dll` | NSIS and Tauri. The installer unpacks them while it runs | No |

SignPath Foundation's [terms](https://signpath.org/terms) allow unsigned upstream files inside a signed
package but forbid signing them with the project's certificate.

Smart App Control checks every program and DLL. It
[has blocked official llama.cpp builds](https://github.com/ggml-org/llama.cpp/issues/30258), so with it
on, Built-in AI and Built-in Qwen3-ASR may stay blocked in a signed Munia. Test this on a device with
Smart App Control on before saying that a signed release works there.

## Order

A signature changes the file, so each step needs the result of the one before:

1. The Windows workflow builds the unsigned ZIP and installer.
2. `sign-windows.ps1 -Step Prepare` packs the installer with a hook
   (`windows-sign-hook.ps1`, Tauri's `signCommand`) that copies out `munia.exe` and the uninstaller.
3. SignPath signs both copies of `munia.exe` and the uninstaller (first approval).
4. `-Step Package` packs the ZIP and the installer again with the signed files.
5. SignPath signs the installer (second approval).
6. `-Step Finish` makes the updater's `.sig` from the signed installer.
7. The `collect` job writes `latest.json` and `SHA256SUMS.txt`.

An updater signature or checksum made before step 5 would not match, and updates would fail. If signing
fails, no draft release is made.

## Turn it on

After SignPath accepts the project:

1. Install the [SignPath GitHub App](https://github.com/apps/signpath) for this repository only, and link
   the GitHub.com trusted build system to the SignPath project.
2. In SignPath, create two artifact configurations with these slugs and the XML from
   [`.signpath/artifact-configurations`](../.signpath/artifact-configurations): `windows-files` and
   `windows-installer`. Update them there whenever the files here change.
3. In GitHub, create the environment `signpath`. Allow only the tags `v*` and the branches
   `release/desktop/*`. Store the SignPath token there as the environment secret `SIGNPATH_API_TOKEN`,
   never as a repository secret.
4. Add the repository variables `SIGNPATH_ORGANIZATION_ID`, `SIGNPATH_PROJECT_SLUG` and, last,
   `SIGNPATH_SIGNING_POLICY_SLUG`. Start with SignPath's test policy.
5. Run the Release workflow by hand on a release branch. Approve both requests in SignPath; each waits
   up to an hour. On a clean Windows device, check the signatures of the installer, `munia.exe` and
   `uninstall.exe`, then install, update from the previous version and uninstall.
6. Change `SIGNPATH_SIGNING_POLICY_SLUG` to the release policy. A tag accepts only signatures that
   Windows trusts.
7. With the first signed release, update the policy page, the README, the release notes script and the
   website, which all say that Windows builds are unsigned.

To turn signing off again, delete `SIGNPATH_SIGNING_POLICY_SLUG`.
