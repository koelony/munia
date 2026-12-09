# Optional profile migration

Mac users updating from a previous bundle identity start with a fresh profile. They can quit the app and run the [standalone migration tool](../../../scripts/migrate-profile/) to restore their older settings. The app has no previous bundle identifiers, credential services or export-format aliases.

| Surface | Behavior |
|---|---|
| macOS profile and WebKit | The optional tool makes a backup and copies the matching previous profile into the new paths. A fresh destination created by the new app requires explicit replacement. |
| SQLite, logs and login item | The tool changes the copied filenames and app login path. It preserves database side files and old logs. Existing app privacy rules still remove the obsolete prototype transcript table. |
| Credentials | The tool copies vault items while preserving the payload and keeps the old entries. Existing destination credentials win. |
| Windows desktop | The published Windows profile path and credential service are already current. They keep working in place. The tool can copy older profiles and credentials when present. |
| Updates and signing | Keep the existing feed, verification key, signing identity and installed bundle path. The app presents a What's New notice explaining the optional tool and the new Mac permissions. |

Keep historical downloads and redirects working. The earlier rename established the preserved updater and signing identity. A public signed upgrade still needs a release candidate signed for the existing feed.

## Koel Cloud follow-up on `feat/desktop-koel-cloud`

Merge the rename into `main` first, then merge `main` into drafts #152–#155. Apply these steps to desktop draft #153. The rename branch has no Relay build of its own.

1. Use `dev.koelony.munia.relay-dev` in the Relay bundle overlay, bundle-ID guard, tests and instructions. Keep each preview suffix verbatim. Only debug builds accept suffixed Relay IDs.
2. Quit the previous build and use the standalone tool with `--profile relay-dev` on macOS or `-Profile relay-dev` on Windows before starting the new build. For a preview, supply its full suffix after the base identifier. Review the dry run before applying. If the new profile already exists, the replace flag backs it up. The tool copies Windows Relay data and WebView2 storage separately.
3. The copy includes `relay-host.json`, `relay-client.json`, identity keys and the relay CA. The tool rebases an absolute host key path only inside the copied profile. Reuse the existing `Munia Dev Relay` credential service and account origin so valid sessions remain usable. A revoked or expired session still has to sign in again.

Test both the canonical Relay profile and a preview with synthetic keys and a test account. Verify the public endpoint is unchanged, the account remains signed in, the host resumes its heartbeat, and a previously paired client can still dictate. Then migrate the existing field-test hosts with their owners.
