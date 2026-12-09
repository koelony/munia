# Identity and build

Names, identifiers and build settings for Munia. Back to [index](index.md).

## Identity

| Where | Value |
|---|---|
| App name, window titles, tray, UI text | Munia |
| Bundle id (`tauri.conf.json`) | `dev.koelony.munia` |
| Crate and library names (`Cargo.toml`) | `munia`, `munia_lib` |
| npm package (`package.json`) | `munia` |
| Data folder, database, keychain service | `dev.koelony.munia`, `munia.db`, `Munia` |
| Env vars and thread names | `MUNIA_*`, `munia-*` |
| Icons | `src-tauri/icons/source/*.svg` |

## Licence

MIT. `LICENSE` carries every required copyright notice.

## Build and signing

- `npx tauri build --bundles app`.
- `rust-toolchain.toml` pins a current stable Rust, so builds do not depend on the machine's
  global default.
- Every build should be signed with one stable certificate, so macOS permissions survive
  rebuilds.

## Updates

There is no auto-updater until Munia publishes its own releases with its own signing key.
