# Releasing

How a maintainer cuts a Munia release. The
[Release workflow](../.github/workflows/release.yml) builds the app on GitHub Actions and creates
a **draft** release. Nothing is public until you publish the draft by hand.

## Branches and tags

Desktop (macOS and Windows), Android and, later, iOS release on their own schedules with their
own version numbers. They share `main`. A release that also changes Koel Cloud or Koel Relay
goes up from the lowest dependency: the [Koel Relay](https://github.com/koelony/koel-relay)
library first, then the services, then the apps. The services must keep serving the oldest
supported app before an app that needs them ships. Record the versions and checksums
in the maintainers' release record.

- **`main` is where work lands.** Every change reaches it through a pull request with the gate
  passing. Merge to `main` only what is meant for the next release, or what ships turned off by a
  feature flag. Unfinished features stay on their pull-request branches until they are ready.
- **Each platform has its own release lines.** Create the branch from `main` when the line's
  features freeze. It lives as long as the line gets fixes.

  | Platform | Release branch | Tag | Version |
  | --- | --- | --- | --- |
  | Desktop (macOS and Windows) | `release/desktop/X.Y` | `vX.Y.Z` | `package.json` and `Cargo.toml`, one version for both systems |
  | Android | `release/android/X.Y` | `android-vX.Y.Z` | `versionName`, plus a `versionCode` for every uploaded build |
  | iOS (planned) | `release/ios/X.Y` | `ios-vX.Y.Z` | Its own version |

  Desktop lines up to 1.3 keep their old names (`release/1.0` to `release/1.3`). Lines from 1.4
  use `release/desktop/X.Y`. Desktop keeps the `vX.Y.Z` tags because the updater and the Release
  workflow use them. Branch protection must match the nested names (`release/**`).
- **A release is an annotated tag** on its release branch (Semantic Versioning: a patch for fixes,
  a minor for features, a major for breaking changes such as a settings format that older builds
  cannot read). The tag starts that platform's workflow. Tags are never moved or reused once a
  release is published. Before that, a failed build may be tagged again (see below).
- **Fixes go to a release branch in one of two ways:**
  - **From `main`:** the fix is merged to `main` first, then cherry-picked onto each affected
    release branch (`git cherry-pick -x <commit>`, so the commit says where it came from), through
    a pull request against that branch.
  - **Hotfix straight to the release branch:** when the fix is urgent or `main` has moved on, open
    the pull request against the release branch. After it is merged, bring the same fix to `main`
    with a second pull request, so the next line has it too.
  - Never merge `main` into a release branch. It would bring unreleased work.
  - A fix in shared code, such as the Koel Cloud client or the Relay protocol, is tested on every
    platform it reaches. Platforms that don't need it keep their current build.
- **Every desktop patch bumps the version and adds its What's New entry on the release branch.**
  The same What's New entry also goes to `main` (the version on `main` stays at its line's last
  value until the next minor or major is prepared), so later releases keep the whole list.
- **Android test builds keep their version name.** Keep the candidate's `versionName` (for
  example `0.1.0`) through testing. Each new upload needs a higher `versionCode` for its package.
  Promoting a build keeps its code. Tag `android-vX.Y.Z` on the commit of the
  build that reaches production. See [Android testing on Google Play](#android-testing-on-google-play).
- CI does not start on pull requests. Run the offline gate locally, and start the
  [CI workflow](../.github/workflows/ci.yml) by hand on the release branch before tagging.

## From staging to a public release

Before a platform freezes its release line, maintainers can build Munia Staging from a
reviewed, recorded integration merge to test the services. When the feature set and
service dependencies pass integration, merge the approved work to `main`. Cut
`release/<platform>/X.Y` from the reviewed `main` commit at feature freeze. Build and test
Munia Staging again from that frozen SHA before making the production build. Record both
SHAs separately. Use local platform builds for integration and staging. Coordinate the
signing, packaging and checksum checks with the platform maintainer.

Every candidate passes these gates in order, on each platform. A failed gate sends the fix to
`main` and then to the release branch, and the candidate starts again at the first gate.

1. **Staging check.** Build Munia Staging from the release branch commit with diagnostics on.
   The team and invited internal testers must be on the staging sign-in allowlist. On Android,
   use the separate Munia Staging app in Play Console on the internal testing track only.
   Never promote it to closed, open or production tracks. Desktop testers download it directly.
2. **Production build.** Build the same commit once as Munia, with the production origins and
   diagnostics off. Every later gate uses this one build.
3. **Internal test.** The team installs that build and checks it against the production
   services: Android from Play's internal testing track, desktop from the draft GitHub release.
4. **Closed test.** Testers get the same build: Android by promotion to the closed testing
   track, desktop as the same signed file. Before the public launch, the production services
   admit only the testers' accounts. Closed testing uses Munia on production, except during
   [the first Play launch](#first-play-launch).
5. **Publish.** With the maintainer's go-ahead, promote the build to production on Play, or
   publish the GitHub release. Use a staged rollout where the store offers one.

Each environment has its own app, and the apps install side by side: Munia Dev for development,
Munia Staging for internal checks, Munia for production. Open the other app to switch environments.
Munia has no runtime setting, hidden menu or debug option that switches environment, because
anything in a public build can be found and turned on. The production build has no diagnostics
log either. When a tester reports a problem, the team reproduces it on Munia Staging.
[Android: test and debug features](https://developer.android.com/privacy-and-security/risks/test-debug)

### First Play launch

A new personal Play developer account must run a closed test with at least 12 testers for
14 days before it can apply for production access. Munia's first Android launch starts that
test before the production services are ready, so until Munia is public on Play, Android
follows these steps instead of the gates above:

1. **Closed test on staging.** Build Munia (`dev.munia.android`) for the staging services with
   diagnostics on, using `-PkoelEnvironment=staging -PappIdentity=munia -PdiagnosticsLog=true`.
   Munia's Google sign-in clients are in the production Google Cloud project from the start, so
   use that project's web client. Koel Cloud staging accepts it for the length of the test.
   Each tester needs a place on the staging sign-in allowlist, on the production project's
   test users while its consent screen is in testing, and on the Play closed testing list.
   **About** shows **Staging service** in this build.
2. **Switch to production.** When the production services are ready, and before applying for
   production access, build Munia once with `-PkoelEnvironment=production` and diagnostics
   off, using the next version code. From then on the gates above apply, starting at the
   internal test. Testers who update in place start signed out on production. The update
   removes their staging session, account device key, cloud dictionary copies and diagnostics
   log, and keeps their local dictionary, direct pairings and settings. See
   [when an update changes the service](../apps/android/README.md#when-an-update-changes-the-service).
3. **Munia Staging on Play.** Until the switch, Munia Staging is installed directly. Its own
   Play Console app, on the internal testing track only, starts at the switch. Register its Play
   app signing certificate for Google sign-in in the dev and staging project then.

Both Munia builds use one package, upload key and version code sequence. The
[release Gradle settings](../apps/android/README.md#builds-for-google-play-testers-and-production)
list the commands.

## What the workflow builds

| File | What it is |
|---|---|
| `Munia_X.Y.Z_aarch64.dmg` | Disk image with the app, for Macs with Apple Silicon |
| `Munia_X.Y.Z_aarch64.zip` | The same app bundle, zipped with `ditto` |
| `Munia_X.Y.Z_aarch64.app.tar.gz` and `.sig` | macOS updater archive and detached signature |
| `Munia-X.Y.Z-windows-x64.zip` | Portable Windows x64 app with llama-server, DLLs and notices. It keeps its data in `userdata` next to `munia.exe`. To update, extract the new ZIP over the folder. |
| `Munia_X.Y.Z_x64-setup.exe` and `.sig` | NSIS installer with the same runtime and a Tauri updater signature |
| `latest.json` | Package URLs and signatures for Apple Silicon and Windows x64 |
| `SHA256SUMS.txt` | SHA-256 of every other release asset |

Windows uses the Windows desktop workflow's Visual Studio x64 shell, Ninja and pinned Vulkan SDK.
The installer and portable build lack Authenticode signatures. Microsoft Defender SmartScreen may
show an unknown-publisher warning, which the user can pass. Smart App Control on Windows 11 can block
them outright, with no exception for a single app. The updater signature authenticates the installer to
Munia and means nothing to Windows. The `sign-windows` job adds Authenticode signatures once SignPath is
set up, and is skipped until then: see [Windows code signing](windows-code-signing.md).
An installed copy offers the update and waits for the user to start setup, which closes the running app.
The final job waits for both builds, combines their updater metadata and creates a single draft on a tag.

The macOS job runs from `apps/desktop/` on a `macos-15` runner (Apple Silicon). Run the app
commands in this guide from `apps/desktop/` unless indicated otherwise. The workflow builds
`llama-server`
(`npm run build:llama-server`), then the app with the same bundle config as `npm run build:app`,
then the DMG with `scripts/build-dmg.sh`: a window with large icons, the app on the left and an
arrow to Applications on the right (`scripts/dmg-settings.py`, background
`src-tauri/icons/dmg/background.svg`). dmgbuild writes that layout itself; Tauri's own DMG step
needs Finder for it and skips it on CI. To try it locally:
`bash scripts/build-dmg.sh "$PWD/src-tauri/target/release/bundle/macos/Munia.app" /tmp/Munia.dmg`.
The release notes come from What's New for that version
(`node scripts/release-notes.mjs X.Y.Z`), followed by install steps.

## Desktop builds for testers and production

The hosted environments use separate apps. They can be installed side by side. Each has its
own data directory, Keychain service and permissions. To change environments, open the other
app. Munia has no runtime setting or hidden menu for switching to staging or dev.

| App | Bundle identifier | Services | Field diagnostics | App updates |
| --- | --- | --- | --- | --- |
| Munia Staging | `dev.koelony.munia.staging` | Staging | On | Off |
| Munia | `dev.koelony.munia` | Production when built with Cloud | Off | Normal release updater |
| Munia Dev Relay | `dev.koelony.munia.relay-dev` | Dev or local tests | On | Off |

**Send Munia Staging directly to approved internal desktop testers.** Test each candidate with staging
services first. Check Google sign-in, device registration, direct and relayed connections,
host selection, dictionary sync, hosted inference and usage with a disposable account. Check
the [diagnostic log](koel-cloud.md#desktop-diagnostics-for-dev-and-field-tests) with synthetic
input. Build Munia from the same commit with the production origins after those checks pass,
then follow [the release gates](#from-staging-to-a-public-release). Record the commit, app,
environment and checksum in the maintainers' release record. The documented staging bundle
targets Apple Silicon macOS. Use a separately tested Windows staging package before
inviting Windows testers. For an ad hoc signed Mac bundle, verify the published checksum
and expect Gatekeeper to require **Open Anyway** on the receiving Mac. Developer ID signing
and notarization remove that manual exception for standard distribution.
[Apple notarization](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution)

Run these macOS commands from `apps/desktop/` after `npm ci`. Each release command builds
the bundled AI server. The Tauri configurations select both the Rust features and Vite mode.

The dev and staging builds select separate public Google desktop client IDs with their API
origins. For a production build with Cloud, set `KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION`
to the dedicated production desktop client ID. The build rejects either test client. Leave
the client secret on the account service. A production debug test without a configured ID
keeps Google sign-in disabled.

```sh
npm run build:staging-app       # Munia Staging.app, release profile
npm run build:production-app    # Munia.app with Cloud, release profile
npm run build:app               # Munia.app without Cloud, release profile
npm run build:dev-app           # Munia Dev.app without Cloud
npm exec -- tauri build --debug --bundles app --config src-tauri/tauri.relay-dev.conf.json
```

The local production build keeps the installed app's identifier, credentials and normal
log. Its updater can install published releases. Only the signed Release workflow produces
update packages. It enables Koelony Cloud production on both macOS
(`tauri.production.conf.json` with `tauri.release.conf.json`) and Windows
(`tauri.windows-production.conf.json` via `-CloudProduction`), using
`KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION` and the production origins in the
[release configuration](#build-configuration-and-signing-inventory).
Never use a staging artifact as a production update.

## Cut a release

### A new line (`X.Y.0`)

1. On a short-lived branch `release/prepare-X.Y.0` from `main`: **bump the version** to `X.Y.0`
   in both places, and keep them equal:
   - `package.json` (`version`): the app's version. The UI (`APP_VERSION`) and Tauri
     (`tauri.conf.json` → `"version": "../package.json"`) read it from here.
   - `src-tauri/Cargo.toml` (`[package] version`; `cargo build` updates `Cargo.lock`). A test
     fails when it differs from `package.json`.
2. **Update What's New**: add an entry for `X.Y.0` at the top of `src/lib/whatsNew.ts`, with
   English strings in `src/i18n/locales/en.json` and Chinese strings in `zh.json`.
3. Merge it to `main` through a pull request, with the offline gate passing.
4. **Create the release branch and tag it:**

   ```sh
   git switch main && git pull
   git switch -c release/desktop/X.Y && git push -u origin release/desktop/X.Y
   git tag -a vX.Y.0 -m "Munia X.Y.0"
   git push origin vX.Y.0
   ```

### A patch (`X.Y.Z+1`)

1. Get the fixes onto `release/desktop/X.Y`: cherry-picks from `main`, or hotfix pull requests
   against it (see above).
2. On `release/desktop/X.Y` (through a pull request against it): bump the version to `X.Y.Z+1` in the
   two places and add its What's New entry. Add the same entry to `main` in a pull request.
3. **Tag the release branch:**

   ```sh
   git switch release/desktop/X.Y && git pull
   git tag -a vX.Y.Z+1 -m "Munia X.Y.Z+1"
   git push origin vX.Y.Z+1
   ```

### Both

- The workflow stops early if the tag does not match the version in `package.json`.
- **Review the draft** under Releases: download the DMG, check it against `SHA256SUMS.txt`,
  install it on a clean account if you can, and read the notes. Then press **Publish release**.
- If the build fails (or the draft needs another fix) before it is published: cancel the run,
  delete the tag (`git push --delete origin vX.Y.Z` and `git tag -d vX.Y.Z`) and any draft it
  left, fix the release branch, then tag again.

## Promo video

Each release gets a 10–15 s video of what is new, made from the app's real UI with the
`promo-video` skill (`.claude/skills/promo-video/SKILL.md`): stills from the capture harness
(`apps/desktop/tools/scripts/capture-promo-stills.mjs`), a film recorded frame by frame
(`apps/desktop/tools/scripts/record-film.mjs`) and synthesised music
(`apps/desktop/tools/scripts/promo-music.py`). Run these commands from the repository root.
The film project lives
in `output/promo-X.Y.Z/` with the video as `munia-X.Y.Z-promo.mp4`; nothing in `output/` is
committed. Make it once the version's What's New is written.

## Updates

Installed copies update themselves from GitHub Releases (plan `auto-update`). The workflow signs
the update package with Tauri's updater key and uploads it with `latest.json`; the app reads
`https://github.com/koelony/munia/releases/latest/download/latest.json`. GitHub redirects the old munia endpoint embedded in 1.3.0
to this manifest. Those clients can verify new Mac updates with the same public key.

- **The key.** The public key is in `src-tauri/tauri.conf.json` (`plugins.updater.pubkey`). The
  private key is the repository secret `TAURI_SIGNING_PRIVATE_KEY` (and
  `TAURI_SIGNING_PRIVATE_KEY_PASSWORD`, empty when the key has no password). The maintainer keeps a
  copy offline; without it no update can ever be signed again, and a new key means users must
  install the next version by hand once. The workflow stops when the secret is missing.
- **Publishing a patch for an older line** (for example 1.0.4 after 1.1.0): untick **Set as the
  latest release**, so `releases/latest` stays on the newest line.
- A local `npm run build:app` builds no update package; `tauri.release.conf.json`, used only by the
  workflow, turns it on.

## Dry run

Actions → **Release** → **Run workflow** builds the same files from the chosen branch (for
example `release/desktop/X.Y`) without a tag. The workflow collects both platforms, the manifest, checksums and notes in a
seven-day artifact and skips the release step.
Use it to check the pipeline before the first real tag.

## Checksums

The workflow runs `sha256sum` over both platforms’ release files and writes `SHA256SUMS.txt`.
To check an individual download on macOS, place the checksum file beside it and run

```sh
shasum -a 256 -c SHA256SUMS.txt --ignore-missing
```

## Signing

The app is signed with the project's own certificate, **Typelite Signing**: a self-signed
code-signing certificate, not an Apple one. It exists for one reason: macOS ties a permission
grant (Accessibility, Microphone) to the app's *signer*. An ad-hoc signed build carries no
signer, only its own hash, so every build and every update silently lost the grant (System
Settings still showed it on, but the shortcuts were dead). With one certificate on every build
the grant survives updates and rebuilds.

What it does not do: Gatekeeper does not trust it, and the app is not notarised. So macOS still
blocks the first launch of a downloaded copy: users right-click the app and choose **Open** (on
macOS 15 and later: System Settings → Privacy & Security → **Open Anyway**), or run
`xattr -dr com.apple.quarantine /Applications/Munia.app`. The release notes and the README
say so.

How it is set up:

- The certificate (a `.p12` with a random password) lives on the maintainer's Mac in
  `~/.tauri/typelite-signing/` next to the updater key, and in the repository secrets
  `APPLE_CERTIFICATE` (base64 of the `.p12`) and `APPLE_CERTIFICATE_PASSWORD`. **Back that
  folder up** with `~/.tauri/typelite-updater.key`: a new certificate means every user loses the
  grant once more, and a lost updater key means no more automatic updates for installed copies.
- The workflow imports the `.p12` into its own keychain, marks it trusted for code signing, and
  builds with `APPLE_SIGNING_IDENTITY: 'Typelite Signing'`. Tauri signs with the hardened
  runtime and `src-tauri/Entitlements.plist`, as before.
- A local `npm run build:app` or `npm run build:dev-app` signs with the same certificate when
  it is in the login keychain (`scripts/signing-identity.sh`), else ad hoc as before. The first
  signed Dev build needs one last `tccutil reset Accessibility dev.koelony.munia.dev`; after
  that, none.
- The certificate was made with `openssl req -x509 … -addext extendedKeyUsage=codeSigning` and
  exported with `openssl pkcs12 -export … -keypbe PBE-SHA1-3DES -certpbe PBE-SHA1-3DES
  -macalg sha1` (macOS refuses OpenSSL 3's default packaging), then imported with
  `security import … -T /usr/bin/codesign` and trusted with
  `security add-trusted-cert -r trustRoot -p codeSign`. It is valid until 2036.
- Copies installed from a release signed ad hoc (1.0.0, 1.0.1) lose the grant one final time
  when they update to the first signed release; the What's New of that release must say so.

## Later: notarisation

With an Apple Developer account, the workflow can sign with a **Developer ID Application**
certificate and notarise, which removes the first-launch warning. Tauri reads these from the
environment, so the steps are:

1. Export the Developer ID certificate as a `.p12` and store it, base64-encoded, in the same two
   secrets, and change `APPLE_SIGNING_IDENTITY` to its name (for example
   `Developer ID Application: Name (TEAMID)`); the import step then needs no trust command.
2. For notarisation, add either `APPLE_ID`, `APPLE_PASSWORD` (an app-specific password) and
   `APPLE_TEAM_ID`, or an App Store Connect API key (`APPLE_API_KEY`, `APPLE_API_ISSUER`,
   `APPLE_API_KEY_PATH`). Tauri then notarises and staples the app during the build.
3. Test the signed build (microphone, paste, Built-in speech and AI) and add any missing
   entitlement to `src-tauri/Entitlements.plist`. Then remove the unsigned-app steps from the
   README and the release notes.

Changing the signer loses every user's Accessibility grant once, so do it with a release whose
What's New says so.

## Run the release check before tagging

Pull requests to `main` and `feat/koel-cloud-integration` test desktop and Android with
Cloud both off and on. The Android jobs check the Relay library and diagnostics in the debug
APKs and build the unsigned release APK and app bundle without signing credentials.

From the repository root with Node and an authenticated GitHub CLI:

```sh
node scripts/release-check.mjs desktop --version X.Y.Z
node scripts/release-check.mjs android --version X.Y.Z
```

The script checks version metadata, What's New, build feature flags and the names of GitHub
settings. It checks `/healthz` on the API and relay origins. It cannot read the values of
GitHub secrets or confirm that Google OAuth will accept a new APK certificate. Use the workflow's
manual dry run and a signed-app smoke test for those checks. The script never creates a tag, pushes
or publishes.

The Android check and the tagged Android workflow require the
[first Android release checklist (#156)](https://github.com/koelony/munia/issues/156)
to be closed. They fail if GitHub is unreachable or the checklist state cannot be verified.
The manual workflow dry run warns and continues with the build. If a maintainer approves an
exception for an open checklist, pass `--allow-open-android-checklist` to the local preflight.
For the tagged workflow, set the `release` environment variable
`ANDROID_ALLOW_OPEN_RELEASE_CHECKLIST` to `true` for that run and remove it afterward.
The override still requires a confirmed GitHub response.

### Build configuration and signing inventory

Create the settings in the repository or environment shown. Keep backups of signing keys in
approved private storage.

| Name | Where | Purpose and how to set it | What happens without it |
| --- | --- | --- | --- |
| `APPLE_CERTIFICATE` | Repository secret | Base64 export of the macOS signing identity as a PKCS#12 file. Follow [Signing](#signing). | macOS release import fails. |
| `APPLE_CERTIFICATE_PASSWORD` | Repository secret | Password for that PKCS#12 export. | The certificate cannot be imported if it is password-protected. |
| `TAURI_SIGNING_PRIVATE_KEY` | Repository secret | Existing desktop updater key. Follow [Updates](#updates) for creation and the matching public key. | Signed desktop updater packaging fails. |
| `TAURI_SIGNING_PRIVATE_KEY_PASSWORD` | Repository secret | Password for the desktop updater key, when the key uses one. | The signer cannot open a password-protected key. |
| `SIGNPATH_SIGNING_POLICY_SLUG` | Repository variable | Turns on Windows signing and selects the SignPath policy. Follow [Windows code signing](windows-code-signing.md#turn-it-on). | Windows files stay unsigned. |
| `SIGNPATH_ORGANIZATION_ID`, `SIGNPATH_PROJECT_SLUG` | Repository variables | The SignPath organization and project. | With signing on, the release fails. |
| `SIGNPATH_API_TOKEN` | `signpath` environment secret | Token of a SignPath user that may submit signing requests. | With signing on, the release fails. |
| `KOEL_API_URL` | Repository variable | Account API origin issued by the service operator. Use only the public HTTPS production origin in a Koel Cloud release. | A release with Koel Cloud fails validation. Development builds can use app defaults. |
| `KOEL_APP_URL` | Repository variable | HTTPS account site origin for the desktop Manage plan link and the Upgrade button in the Android `ghos` build. The `google-play` build leaves it out. | Desktop Cloud release validation fails. The Android `ghos` build uses its environment's default. |
| `KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION` | Repository variable | Dedicated public Google desktop OAuth client ID for production Koelony Cloud sign-in. | Signed desktop Cloud release builds fail. |
| `KOEL_RELAY_URL` | Repository variable | TLS relay origin issued by the relay operator. Use only the public HTTPS production origin in a Koel Cloud release. | A release with Koel Cloud fails validation. Development builds can use app defaults. |
| `ANDROID_ALLOW_OPEN_RELEASE_CHECKLIST` | `release` environment variable | Optional maintainer-approved exception. Set to `true` for a tagged Android run with an open checklist. | An open checklist blocks the tagged release. |
| `MUNIA_ANDROID_VERSION_CODE` | `release` environment variable | Set to the tested Munia production build’s code before tagging. | A tagged Android build fails without a valid code. |
| `ANDROID_KEYSTORE_BASE64` | `release` environment secret | Base64 of the authorized Android release keystore. Follow the [Android signing guide](https://developer.android.com/studio/publish/app-signing). | The Android signing job cannot run. |
| `ANDROID_KEYSTORE_PASSWORD` | `release` environment secret | Password for that keystore. | The signer cannot open the keystore. |
| `ANDROID_KEY_ALIAS` | `release` environment secret | Alias of the authorized entry in the keystore. | The signer cannot find the signing key. |
| `ANDROID_KEY_PASSWORD` | `release` environment secret | Password of the signing entry. Use the keystore password as well if they are the same. | The signer cannot unlock the signing key. |
| `GITHUB_TOKEN` | Automatic Actions credential | GitHub issues it per job. The Android build reads the release checklist. The publishing jobs request permission to write release contents. | A build cannot create its draft release without the publishing permission. |

[Koel Cloud CI configuration](../.github/koel-cloud.json) records which platform releases
include Koel Cloud. When the desktop depends on KoelRelay, Cargo fetches the public repository
at the revision in the desktop manifest. Update the platform's release flag in the same
change that enables Koel Cloud in the signed application. These flags control validation and do not
enable an app feature. The preflight also checks the Tauri configurations and packaging
commands used by the desktop release jobs and looks for an Android account service in the
release source set. Optional local overlays alone do not enable the release jobs. The workflows set `VITE_KOEL_API_URL`, `VITE_KOEL_RELAY_URL` and `VITE_KOEL_APP_URL` for desktop
and `KOEL_API_URL` and `KOEL_RELAY_URL` for Android when the repository variables are set. Keep
password test login and test CA certificates out of release builds. Production service credentials
stay on the services, not in GitHub's client builds.

## Android APK and Play bundle releases

Android has separate version metadata and tags. When Android is present, use the
[Android release workflow](../.github/workflows/android-release.yml). A manual run assembles,
signs and verifies the ARM64 APK and Android App Bundle (AAB). Each workflow artifact
contains its own checksum. Use `android-signed-apk` for sideloading and `android-play-bundle`
for manual Play Console upload. Confirm that the configured certificate is the registered
Play upload certificate before uploading. The workflow never submits a build to Play.
The APK is built with `-Pdistribution=ghos` and the bundle with `-Pdistribution=google-play`, so the
app can follow [each store's rules](../apps/android/README.md#builds-for-google-play-testers-and-production).
A manual run on a branch without Android skips the build. Tags without the app fail with a message.
Create the `release` environment and restrict it to approved dry-run branches and protected
`android-v*` tags before adding the signing secrets.

On `release/android/X.Y`, set the candidate's `versionName` to `X.Y.Z` in
`apps/android/app/build.gradle.kts`, match the JNI package and lockfile version, and add a
`## X.Y.Z` entry to `apps/android/CHANGELOG.md`. The release check reads this source version.
Run it and the manual workflow before tagging.

Reserve code 1 for local builds. For each package, take one more than the highest code already
uploaded to Play or reserved for that package, across all tracks and release branches. Start at 2.
Record it before building. Keep counting across patches and new lines, including hotfixes.
Use the [release Gradle settings](../apps/android/README.md#builds-for-google-play-testers-and-production)
for local builds. For Munia, enter the new code as the manual workflow's `version_code` input.
Leaving it blank produces a dry run with the local default. Never upload a dry run.
The workflow takes the name from the checked source version. Before tagging, set the `release`
environment's `MUNIA_ANDROID_VERSION_CODE` to the code that reached production. The tag rebuilds
the APK for the GitHub draft. Keep the original tested AAB on Play.

Verify that the APK installs over the last release with the same signing certificate. A release
that uses Google sign-in needs the signing certificate registered for its package before rollout.

An authorized `android-vX.Y.Z` tag creates a **draft prerelease** with the signed APK and
`SHA256SUMS.txt`. The workflow verifies the APK signature and matches its certificate against
the configured signing entry before uploading. It cleans the temporary keystore and marks the
prerelease explicitly as not latest. When reviewing or publishing the draft, keep it a prerelease
and keep **Set as the latest release** off. The desktop updater reads `releases/latest` and must
continue to see a desktop release. [GitHub release settings](https://docs.github.com/en/rest/releases/releases#create-a-release)

The Android workflow uses the Linux NDK host and Bash on an Ubuntu runner. The preview JNI
build script uses an empty Bash array for release Cargo flags, which fails under macOS Bash
3.2 with nounset. Use Bash 4 or newer for a local Android APK build. Desktop packaging and artifact names stay the same.

### Android testing on Google Play

There are two Android apps, one per hosted environment. They install side by side and never
share data or sign-in.

| App | Package | Services | Diagnostics | Distribution |
| --- | --- | --- | --- | --- |
| Munia | `dev.munia.android` | Production | Off | Google Play: internal, closed, then production tracks |
| Munia Staging | `dev.munia.android.staging` | Staging | On | Separate Play Console app, internal testing only |

The `.clouddev` debug package is for development devices only and never goes to Play.
Until Munia is public on Play, its first closed test runs Munia against staging and Munia
Staging has no Play app yet. See [First Play launch](#first-play-launch).

- **One binary per Munia release.** Each Play track gets the same production build, and a build
  moves from internal to closed to production by promotion in Play Console. Nothing is rebuilt
  between tracks, so testers run exactly what ships.
- **Staging access.** Add the team and invited internal testers to the Munia Staging internal
  track and the staging sign-in allowlist. Play access alone cannot grant sign-in. Share the
  opt-in link only with those testers. Never use closed, open or production tracks for this app.
  After the staging check, build the same commit as Munia with production origins.
  See [the release gates](#from-staging-to-a-public-release).
- **Testing before launch.** The internal and closed tracks run Munia against the production
  services, which before the public launch are open only to the team's and testers' Google
  accounts. Grant closed testers Lite from the admin site.
- **Signing.** Use Play App Signing for each app. The `release` environment holds Munia's
  production upload key. For Munia Staging, import the existing staging app signing key with
  Play's encrypted key export tool (PEPK) before the first upload. This keeps Play installs
  compatible with locally signed staging APKs. Check both certificate fingerprints under
  **App integrity** and register each distinct package and SHA-1 pair for Google sign-in:
  Munia's in the production Google Cloud project, whichever services the build uses, and Munia
  Staging's in the dev and staging project. Release builds refuse a web client from the other
  project. Keep staging and production keys separate.
- **Munia tracks.** The team checks production services on the internal track. Closed testing
  is for invited testers. A personal developer account created after 13 November 2023 needs at
  least 12 testers opted in to a closed test for the last 14 days before it can apply for
  production. Time on the internal track doesn't count.
  [Testing requirements](https://support.google.com/googleplay/android-developer/answer/14151465)
- **Version codes.** Both apps keep the line's `versionName` (for example `0.1.0`) during testing
  and take a new, higher `versionCode` for every upload. Record each build (app, services,
  version code, commit, checksum, track) in the maintainers' release record. Tag `android-vX.Y.Z` on the commit of
  the Munia build that reaches production.
- **Store listing and declarations.** Before closed testing, complete the privacy policy URL, Data
  safety, content rating, app access and target audience. Munia also needs the Accessibility API
  declaration with its prominent disclosure, and the foreground service declaration for the
  `microphone` and `connectedDevice` types.
- **Payments.** The Android app sells nothing and links to no purchase page. People manage their
  plan on the account site. Google Play's payments policy covers any purchase flow inside the app.
  [Payments policy](https://support.google.com/googleplay/android-developer/answer/9858738)
