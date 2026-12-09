# Name inventory

The base revision has 1,095 matching lines across 264 tracked files (`git grep -i oratype`). This inventory is part of [rename-to-munia](index.md).

| Group | Decision |
|---|---|
| Cargo, bundle metadata, resource names, process names and paths | Use Munia, including Rust imports, logs, temporary paths, tool invocations and preset/dictionary output suffixes. Mac identifiers match Windows. |
| Runtime settings and saved names | Migrate bundle-scoped profiles, web storage, logs, database, login items, audio mute markers and credential namespaces. Preserve legacy names as input aliases only. |
| Tests, examples, scripts, CI and contributor skills | Use Munia in active examples, test words, tool arguments and environment variable names. Compatibility tests retain the literals that past releases wrote. |
| App copy and current documentation | Use Munia in the UI, permissions guidance, README, active guides, plans and release instructions. |
| Recorded datasets, benchmark snapshots and dated research | Preserve model outputs, recordings, prompts, expected transcripts and the historical reports and reproduction instructions that describe them. These are evidence for earlier versions and named fixtures. |
| Previous rename plan, released What's New and former-name attribution | Preserve historical descriptions and the README's former-name line for readers with an older install. |
| Public redirects and upstream identities | Keep prior published links where needed for old installs and historical records. Active links point to the current project. |
| Signing and Windows trust | Preserve the signing certificate name and updater key. Bundle publisher changes the installer and executable metadata. Signed trust prompts take their publisher from the certificate. |
| External application IDs | Preserve identifiers for third-party apps and providers. The rename applies to this product. |

Drafts #152–#155 merge this work from main. Resolve platform bundle overlays before release and carry the isolated Relay profile suffixes over in #153 without changing their scopes.
