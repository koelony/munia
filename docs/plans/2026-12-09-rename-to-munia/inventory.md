# Name inventory

The base revision had 1,095 matches for the former name across 264 tracked files. This inventory is part of [rename-to-munia](index.md).

| Group | Decision |
|---|---|
| Cargo, bundle metadata, resource names, process names and paths | Use Munia, including Rust imports, logs, temporary paths, tool invocations and preset/dictionary output suffixes. Mac identifiers match Windows. |
| Runtime settings and saved names | Migrate bundle-scoped profiles, web storage, logs, database, login items, audio mute markers and credential namespaces. Preserve legacy names as input aliases only. |
| Tests, examples, scripts, CI and contributor skills | Use Munia in active examples, test words, tool arguments and environment variable names. Compatibility tests retain the literals that past releases wrote. The local Whisper setup script recognizes the old LaunchAgent label so an explicit install or uninstall can retire it. |
| App copy and current documentation | Use Munia in the UI, permissions guidance, README, active guides, plans and release instructions. |
| Test words, speech evaluation and benchmark records | Use neutral words in test inputs and expected text. Replace the affected synthetic recordings and dictionary terms in the active corpus. Mark excerpts from earlier measured clips as redacted and preserve measured numbers. |
| Previous rename plan, Swift prototype, test audit, published What's New and attribution | Fold the earlier plan’s useful migration and redirect details into the current plan. Use Munia in prototype notes, audits, release notes, dated research and other plans. Keep only the README’s former-name line and literals needed to recognize old on-disk names. |
| Public redirects and upstream identities | Keep prior published links where needed for old installs and historical records. Active links point to the current project. |
| Signing and Windows trust | Preserve the signing certificate name and updater key. Bundle publisher changes the installer and executable metadata. Signed trust prompts take their publisher from the certificate. |
| macOS-managed state | Leave permission grants, disposable caches and OS-owned preference files under their existing identifiers. Munia’s own settings and WebKit storage use the profile directories covered by the migration. |
| External application IDs | Preserve identifiers for third-party apps and providers. The rename applies to this product. |

Drafts #152–#155 take the rename by merging `main` after it lands. The [Koel Cloud follow-up](migration.md#koel-cloud-follow-up-on-featdesktop-koel-cloud) covers the isolated Relay profile scopes and field-test upgrade.

The compatibility literals are in `rename_migration.rs` (bundle prefix, folder and file names, and mute marker), `credentials.rs` (vault services), `dictionary_io.rs` and `storage/preset_share.rs` (export markers), and `scripts/setup-local-whisper.sh` (previous launch agent). Tests use the same constants when they need a previous identifier.
