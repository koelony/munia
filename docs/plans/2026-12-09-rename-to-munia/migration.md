# First launch and update

How the installed profile follows the bundle identity, part of [rename-to-munia](index.md).

| Surface | Migration |
|---|---|
| macOS app data and WebKit | Move the matching former directory, falling back to the matching Typelite directory. Release, dev and Relay stay isolated. An existing destination wins and its older siblings are retained. |
| SQLite | Converge on `munia.db` inside the selected profile. Carry any journal, WAL and SHM before the database so a retry can complete an interrupted move. Never overwrite a destination. The app still removes the obsolete transcript table from pre-release builds as part of its existing privacy cleanup. |
| Logs | Move the corresponding legacy directory and current/rotated log files before opening the new log. Preserve files when the destination has logs already. |
| Login item and mute recovery | Refresh an existing Munia login item if its executable changed. Remove older items after the replacement or disabled preference has been applied. Recognize the former crash markers during recovery. |
| Credential services | Read Munia or Munia Dev first, then the matching former and Typelite services on a miss. Copy the original payload while retaining timestamps. Old items remain until explicit removal. Windows keeps its existing Munia service and can look up an older item of the same flavor. |
| Exports | Write Munia preset and dictionary markers from now on. Accept all previously supported markers and legacy filenames. |
| Updater and bundle | Keep the current release feed, signing key and the installed bundle path during an update. Tauri restarts through the new bundle's executable metadata. An older folder name does not affect the bundle's displayed name or profile migration. |

The earlier Typelite rename established the compatibility rules for profile moves, lazy credential copies and fresh permission grants. Keep old repository redirects and historical download links working. The earlier rename also kept the original signing identity and moved the former website to a permanent redirect. This change leaves those services in place. Verify an update from a currently shipped Mac bundle in an isolated profile before publishing. The release owner includes the one-time Mac permission notice in What's New.

## Koel Cloud follow-up on `feat/desktop-koel-cloud`

Merge the rename into `main` first, then merge `main` into drafts #152–#155 before merging those branches. Apply these steps to desktop draft #153. The rename branch has no Relay build of its own.

1. Change `tauri.relay-dev.conf.json`, the Relay bundle-ID guard, and its matching tests and build instructions together. Use the previous Mac bundle identifier prefix from `rename_migration.rs` with `.relay-dev` as the source for `dev.koelony.munia.relay-dev`. Keep each preview suffix verbatim, for example `.relay-dev.ui-preview` and its nested suffixes, so each preview keeps its own data. Keep the existing rule that only debug builds accept suffixed Relay IDs.
2. Stop the previous build before the first launch of the new one. Reuse the early profile move on macOS. On Windows, apply the same Relay-only move to the old identifier under Roaming AppData and to its WebView2 storage under Local AppData, before Tauri opens either. The stable Windows profile keeps its current identifier and paths. Move each old directory only if its new destination does not exist. If both exist, leave both intact and resolve that conflict before running the field-test update.
3. Move the Relay profile as a unit. Besides normal settings, preserve `relay-host.json`, `relay-client.json`, `relay-host.key`, `relay-client.key`, `relay-account.key`, and any relay CA file. The host file contains registration and grants. Keep the existing identity keys and permissions so devices stay paired and the account sees the same endpoint. If a saved absolute key path points inside the moved directory, rebase just that path once. Keep paths outside it as configured. Fail visibly if a registered host's expected key is missing or does not match, so startup cannot replace it with a new identity.
4. Keep the Relay credential service `Munia Dev Relay` on both platforms. It stores provider keys and the Koel Cloud session under `account-dev` for the configured account origin. Preserve that origin and the WebView account state through this update. A valid existing session should resume with the same registration. An expired or revoked session follows the normal sign-in path.

Test the canonical Relay profile and a suffixed preview profile with synthetic keys and a test account on macOS and Windows. Launch the new build twice and verify the public endpoint is identical, the existing account stays signed in, the host resumes its heartbeat, and a previously paired client can still dictate. Only then update the existing field-test hosts.
