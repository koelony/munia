# Complete the Munia rename

Munia uses its current name for the desktop executable, Mac identifier, credentials, logs, developer tooling, and visible text. A standalone migration tool can copy a previous profile before or after the first launch. Windows metadata names Koelony as the publisher across bundle variants.

Status: ready for review (2026-12-09)

## Goals and non-goals

- Offer an optional tool to carry over settings, dictionary, databases, downloaded models, window storage and API keys from either former Mac identity.
- Keep existing Windows profile paths, updater signing and public release URLs working.
- Make Mac users aware of the one-time Accessibility and Microphone grants. Automation may also prompt again. Windows trust prompts that require Authenticode use the signing certificate, independently of the metadata publisher.

## Key decisions

| Decision | Reason |
|---|---|
| Use `munia`, `munia_lib` and `dev.koelony.munia`, with matching dev and Relay suffixes | Mac and Windows share one naming convention. |
| Start a fresh Mac profile by default and put the optional migration in a standalone tool | The app carries no previous identity names and never reads the previous profile on its own. |
| Keep the updater feed and verification key | Existing installations already poll and trust them. |
| Set the base bundle publisher and copyright to Koelony | Windows executable resources and installer metadata inherit the brand. Authenticode identity stays with the signing certificate. |
| Build on main and leave drafts #152–#155 on their own branches | They take the rename by merging main. #153 also applies the identifier convention to its Relay and isolated previews. |

## Parts

| File | Covers |
|---|---|
| [migration.md](migration.md) | Profile, credential, bundle and updater compatibility, including the [Koel Cloud follow-up](migration.md#koel-cloud-follow-up-on-featdesktop-koel-cloud) |
| [inventory.md](inventory.md) | Existing uses and deliberate compatibility exceptions |

## Open questions

- The release owner assigns the version and can fold the Mac permission notice into that version's What's New entry.
- If Windows still shows an unknown publisher in a trust prompt, that installation needs an Authenticode signature from the desired publisher.
