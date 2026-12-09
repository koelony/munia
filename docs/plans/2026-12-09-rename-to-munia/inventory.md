# Name inventory

The base revision had 1,095 matches for the former name across 264 tracked files. This inventory is part of [rename-to-munia](index.md).

| Group | Decision |
|---|---|
| Cargo, bundle metadata, resource names, process names and paths | Use Munia, including Rust imports, logs, temporary paths, tool invocations and preset/dictionary output suffixes. Mac identifiers match Windows. |
| Runtime settings and saved names | The app starts with its current bindings. The optional standalone tool copies profiles, WebKit storage, logs, databases, login items, mute markers and credentials. |
| Tests, examples, scripts, CI and contributor skills | Use Munia in active examples, test words, tool arguments and environment variable names. Compatibility fixtures live with the standalone tool. The local Whisper setup script uses the current LaunchAgent label. |
| App copy and current documentation | Use Munia in the UI, permissions guidance, README, active guides, plans and release instructions. |
| Test words, speech evaluation and benchmark records | Use neutral words in test inputs and expected text. Replace the affected synthetic recordings and dictionary terms in the active corpus. Mark excerpts from earlier measured clips as redacted and preserve measured numbers. |
| Previous rename plan, Swift prototype, test audit, published What's New and attribution | Fold the earlier plan’s useful migration and redirect details into the current plan. Use Munia in prototype notes, audits, release notes, dated research and other plans. Keep only the README’s former-name line and the standalone migration folder’s fixtures and identifiers. |
| Public redirects and upstream identities | Keep prior published links where needed for old installs and historical records. Active links point to the current project. |
| Signing and Windows trust | Preserve the signing certificate name and updater key. Bundle publisher changes the installer and executable metadata. Signed trust prompts take their publisher from the certificate. |
| macOS-managed state | Leave permission grants, disposable caches and OS-owned preference files under their existing identifiers. Munia’s own settings and WebKit storage use the profile directories covered by the migration. |
| External application IDs | Preserve identifiers for third-party apps and providers. The rename applies to this product. |

Drafts #152–#155 take the rename by merging `main` after it lands. The [Koel Cloud follow-up](migration.md#koel-cloud-follow-up-on-featdesktop-koel-cloud) covers the isolated Relay profile scopes and field-test upgrade.

The [standalone tool](../../../scripts/migrate-profile/) contains the old profile identifiers and service names, along with tests. The app uses only the current export markers.
