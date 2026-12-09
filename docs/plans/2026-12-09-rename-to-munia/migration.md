# First launch and update

How the installed profile follows the bundle identity, part of [rename-to-munia](index.md).

| Surface | Migration |
|---|---|
| macOS app data and WebKit | Move the matching OraType directory, falling back to the matching Typelite directory. Release, dev and Relay stay isolated. An existing destination wins and its older siblings are retained. |
| SQLite | Converge on `munia.db` inside the selected profile. Carry any journal, WAL and SHM before the database so a retry can complete an interrupted move. Never overwrite a destination. The app still removes the obsolete transcript table from pre-release builds as part of its existing privacy cleanup. |
| Logs | Move the corresponding legacy directory and current/rotated log files before opening the new log. Preserve files when the destination has logs already. |
| Login item and mute recovery | Refresh an existing Munia login item if its executable changed. Remove older items after the replacement or disabled preference has been applied. Recognize the former crash markers during recovery. |
| Credential services | Read Munia or Munia Dev first, then the matching OraType and Typelite services on a miss. Copy the original payload while retaining timestamps. Old items remain until explicit removal. Windows keeps its existing Munia service and can look up an older item of the same flavor. |
| Exports | Write Munia preset and dictionary markers from now on. Accept all previously supported markers and legacy filenames. |
| Updater and bundle | Keep the current release feed, signing key and the installed bundle path during an update. Tauri restarts through the new bundle's executable metadata. An older folder name does not affect the bundle's displayed name or profile migration. |

Use the [previous rename](../2026-10-20-rename-oratype/index.md) as the compatibility baseline. This change does not alter repository redirects or signing credentials. Verify the update from a currently shipped Mac bundle in an isolated profile before publishing. The release owner includes the one-time Mac permission notice in What's New.
