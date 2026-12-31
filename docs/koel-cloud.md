# Koel Cloud setup and deployment

Koel Cloud is optional. Default desktop builds run locally or use providers configured
by the user. In a build with Cloud integration enabled, devices can also
pair directly without signing in.

- **The account API** signs users in, registers devices, lists hosts and checks which devices can use
  a host. It runs as a Cloudflare Worker with a D1 database.
- **The relay** forwards encrypted traffic when devices cannot connect directly. The selected host
  runs Speech, Polish and Search. Signing in does not give Koelony a copy of your provider keys.

## Recording and uploads

Desktop dictation, Ask voice input and Android recordings stop automatically after
ten minutes. A service can require a shorter deadline. A direct Qwen Cloud preset
uses four minutes. Old duration settings no longer change the deadline.

For a paired host or Koel Cloud, Android sends chunks of up to 28 seconds while
recording. Desktop sends up to 30 seconds per request after capture stops. Each
client joins the replies in order before polishing or translating the take.

## Local and cloud dictionaries

The **Local** dictionary is always available. Sign in and turn on **Use cloud dictionary**
to include a second dictionary for this account. The Local and Cloud tabs choose which
list you edit. Dictation uses both, with local edits taking priority for duplicate words
and corrections. Switching Cloud off returns to Local immediately.

To share one entry, copy a local word or correction to Cloud Personal. The two copies
can be edited independently. To keep a word only in Cloud, add it directly on the
Cloud tab. **Refresh** sends pending cloud changes and checks for edits from other
devices. Cloud edits also sync automatically. Turning Cloud off preserves pending edits
for the same account. **Delete from account** clears the shared dictionary after
confirmation and leaves Local intact. If another device cleared the account dictionary,
Cloud turns off. To recover edits that had not synced, turn Cloud back on and choose
**Restore pending cloud edits**.

Dictionary sync never uploads the Local list. Speech and text processing have separate
settings. A selected provider or paired host can still receive relevant vocabulary
and corrections as part of a request. Koelony Cloud speech recognition gets up to 40
words with their pronunciations, in the same request body as the audio. Munia checks
that the service takes them first and sends the recording alone if it does not.

When upgrading with sync enabled, the previously shared dictionary stays with its
account, including edits waiting to sync. New local entries start in a separate list.
A dictionary that has never synced stays local.

## Desktop speech after sign-in

In a Cloud-enabled build, signing in from Account or the setup tour selects Koelony Cloud for
speech and AI after the service confirms availability. Dictation sends audio and text to that
service. To use a local model or a paired device instead, choose it in Settings → Speech.
Reopening the app, renewing the same expired session or linking Google keeps the current choice.
If the service cannot be selected, the account stays signed in and the user can retry in Relay.
Dictionary sync remains a separate choice.

Free accounts have a Lite link next to Manage plan. While using Cloud, Settings and Relay
also show it once at least 80% of the weekly word allowance has been used.

## Environments

Choose the app for the environment. Each app has its own sign-in, data and permissions.
Munia has no runtime switch to another environment. The hosted origins are fixed when the
app is built. See [Desktop builds for testers and production](releasing.md#desktop-builds-for-testers-and-production).

| Desktop app | Koel Cloud API | Relay | Account site |
| --- | --- | --- | --- |
| Munia with Cloud | `https://api.koelony.com` | `https://relay.koelony.com` | `https://app.koelony.com` |
| Munia Staging | `https://api-staging.koelony.com` | `https://relay-staging.koelony.com` | `https://app-staging.koelony.com` |
| Munia Dev Relay | `https://api-dev.koelony.com` | `https://relay-dev.koelony.com` | `https://app-dev.koelony.com` |

The team and invited internal testers on the staging sign-in allowlist download Munia Staging
directly for desktop or join its separate Android app's Play internal test. A configured origin does not
guarantee service availability. Check the target services before a test. Use disposable
accounts and device registrations for local testing.

## Build settings

Set these before building. The origins are public configuration embedded in the builds. They do
not belong in an app secret. Never put a credential in a URL or pass a private key to the client
build. The client app does not ship with a server secret. User sessions and device keys are created
at runtime. The optional relay CA certificate is public trust material, not its signing key.

| App | Setting | Default | Example and where it is read |
| --- | --- | --- | --- |
| Desktop | Cloud integration | Off | `cloud-integration` provides the shared native code. A release with Cloud requires exactly one of `cloud-staging` or `cloud-production`. |
| Desktop | Staging | Off | `npm run build:staging-app` selects the staging Tauri overlay, Cargo's `cloud-staging` and Vite's `staging` mode. |
| Desktop | Production | Cloud off | `npm run build:production-app` selects `cloud-production` in Cargo and Vite. `npm run build:app` uses Vite's standard `production` mode without Cloud. |
| Desktop | Relay Dev | Off | `--debug --config src-tauri/tauri.relay-dev.conf.json` selects Cargo's `relay-dev` and `relay-dev-logs` and Vite's `cloud-integration` mode. |
| Desktop | Field diagnostics | Off in Munia | Always on in Munia Staging. `relay-dev-logs` also enables the same diagnostics for isolated Relay Dev previews. |
| Desktop | `VITE_KOEL_API_URL` | Environment API | Relay Dev accepts a local Worker at `http://localhost:8787`. Google sign-in requires the selected hosted API. |
| Desktop | `VITE_KOEL_RELAY_URL` | Environment relay | Export `https://localhost:8443` for a local TLS relay in Relay Dev. Vite and Rust both read this setting at build time. |
| Desktop | `VITE_KOEL_APP_URL` | Environment account site | HTTPS origin for Manage plan. |
| Desktop | `VITE_AGENT_TEST_LOGIN` | Unset | Set to `1` only in Relay Dev for password test forms. Hosted release builds exclude password login. |
| Android | `cloudIntegration` | OFF in standard debug and release builds | Use `:app:assembleDebug -PisolatedCloudApp=true -PdiagnosticsLog=true` to enable Cloud integration in an isolated development build. The Gradle property overrides the debug default. |
| Android | `koelEnvironment` | Unset (dev origins in debug, Cloud left out of release) | `staging` or `production`. Required for Koel Cloud in a release build. Selects that environment's API and relay origins. See [Builds for Google Play testers and production](../apps/android/README.md#builds-for-google-play-testers-and-production). |
| Android | `KOEL_GOOGLE_WEB_CLIENT_ID` | The dev web client, only without `koelEnvironment` | The Google web client of the target environment. Gradle writes `BuildConfig.GOOGLE_WEB_CLIENT_ID`. |
| Android | `KOEL_API_URL` | `https://api-dev.koelony.com` | `-PKOEL_API_URL=http://10.0.2.2:8787` for the emulator's host. Gradle writes `BuildConfig.KOEL_API_URL`. Use HTTPS for hosted origins. The loopback and emulator-host HTTP origins are for local tests. |
| Android | `KOEL_RELAY_URL` | `https://relay-dev.koelony.com` | `-PKOEL_RELAY_URL=https://10.0.2.2:8443` for the local TLS relay. Gradle writes `BuildConfig.KOEL_RELAY_URL`. A relay origin must use HTTPS. |
| Android | `KOEL_RELAY_CA` | Unset; use WebPKI | `-PKOEL_RELAY_CA=/path/to/test-ca.der`. Gradle bundles the public X.509 CA in the debug resources. PEM and DER are accepted. Hostname checks remain enabled. |
| Android | `isolatedCloudApp` | Absent; application ID `dev.munia.android` | `-PisolatedCloudApp=true` adds the debug suffix `.clouddev`. This also defaults Cloud integration to ON. This app has separate data and a separate Google client registration. |
| Android | `agentTestLogin` | False | `-PagentTestLogin=true` exposes password test forms through `BuildConfig.AGENT_TEST_LOGIN` in the debug account screen. |

Desktop reads [the shared origins](../apps/desktop/cloud-origins.json) when building the
frontend and native app. Staging and production reject conflicting overrides. All hosted
origins require HTTPS. Only Relay Dev accepts local test settings.

An Android `-P` setting takes precedence over the corresponding environment variable for the three
`KOEL_*` settings. The settings are read in Android's `apps/android/app/build.gradle.kts`. Rebuild
to change an origin or an Android CA. Only Munia Dev Relay can load a test relay's public CA at runtime
from `relay-ca.der` in the Relay Dev app data directory.

## Build against hosted dev

1. On desktop, use the debug build in the [Munia Dev Relay build guide](relay-xperia-dev.md#build-and-open). On Android, use JDK 17,
   SDK Platform 36, NDK 27.1.12297006 and Rust with the `aarch64-linux-android` target. Run
   the dev command in the [Android build guide](../apps/android/README.md#koel-cloud-development-builds)
   on a supported macOS or Linux build host.
2. Leave the origins and CA at their defaults. Use the approved Google sign-in on each device.
   Register the devices, configure the host's Speech preset and turn on hosting. Use names
   that distinguish the test devices without exposing account details.
3. Select the host from the other device and check a synthetic dictation. Confirm a direct
   connection and, separately, a relay connection where direct connectivity is unavailable.
   Ask the relay operator to admit the registered test endpoints if needed. A relay health
   check alone cannot prove that a device can connect.

## Desktop diagnostics for dev and field tests

Use Munia Staging for team tests on the release profile. Use the debug Relay Dev
configuration for dev services, local tests and isolated previews. Both record account,
Speech and Polish timings, route changes, errors and host start and stop events. Keep
dictated or translated text, transcripts, clipboard contents, account names, email
addresses, tokens, device IDs and network addresses out of logs.

Each hold on Koelony Cloud adds a `Hold live text` line: how its connection ended (`outcome`),
when it was ready and over (`ready_ms`, `over_ms`), the number of drafts and their model time,
and how many phrases came over the connection (`finals`) or as ordinary requests (`fallbacks`).

| App | macOS | Windows |
| --- | --- | --- |
| Munia Staging | `~/Library/Logs/Munia Staging/munia.log` | `%LOCALAPPDATA%\Munia Staging\Logs\munia.log` |
| Munia Dev Relay | `~/Library/Logs/Munia Dev Relay/munia.log` | `%LOCALAPPDATA%\Munia Dev\Logs\munia.log` |
| Munia (normal log only) | `~/Library/Logs/Munia/munia.log` | `%LOCALAPPDATA%\Munia\Logs\munia.log` |

A [portable Windows copy](guides/portable-windows.md) logs to `userdata\Logs\munia.log` next to
`munia.exe` instead.

Only Relay Dev accepts isolated preview identifiers. For a preview, look for the same
filename one level deeper in the bundle-ID subdirectory. For a field preview that needs the existing Relay Dev account and provider credentials, launch
with `--reuse-relay-credentials`. UI previews use temporary credentials by default.
Staging and development logs keep at most 10 MiB across the current file and
one rotated file. The app removes entries older than 24 hours on startup and checks again
during writes and rotation.

## Work on Munia and KoelRelay together

Cargo fetches KoelRelay at the revision pinned in the desktop Cargo manifest,
`eb4d978772dbb5982854cfb543fe5d81ef2a6d75`. This revision supports multipath sessions and event-driven admission.
For local changes to both projects, put this in a local TOML file outside the Munia checkout
and substitute your local KoelRelay path.

```toml
[patch."https://github.com/koelony/koel-relay"]
koel-relay = { path = "/absolute/path/to/koel-relay" }
```

From `apps/desktop/src-tauri`, run
`cargo --config /path/to/local-koel-relay.toml check --features cloud-integration`.
The override can update `Cargo.lock` to use the local source. Run the check again without
the override before committing and verify that the lockfile points to the pinned Git
revision. Keep the local config outside the commit.

## Build against a local account API and relay

These steps assume an account API on `http://localhost:8787` with disposable test accounts, and a
relay on `https://localhost:8443` whose test certificate covers the names or loopback addresses
the clients use. Change the ports below if yours differ.

1. For desktop, export `VITE_KOEL_API_URL=http://localhost:8787`,
   `VITE_KOEL_RELAY_URL=https://localhost:8443` and `VITE_AGENT_TEST_LOGIN=1`. Put a copy of the
   public CA in DER format in the isolated Relay Dev data directory as `relay-ca.der`. Build the
   debug app and sign in under **Test login (agents)**.
2. For an Android emulator, build from `apps/android` with
   `./gradlew :app:assembleDebug -PisolatedCloudApp=true -PagentTestLogin=true -PKOEL_API_URL=http://10.0.2.2:8787 -PKOEL_RELAY_URL=https://10.0.2.2:8443 -PKOEL_RELAY_CA=/path/to/test-ca.der`.
   Include the diagnostics switch from the [Android build guide](../apps/android/README.md#koel-cloud-development-builds).
   This uses the emulator host's loopback services. An actual device needs a reachable HTTPS
   service with matching TLS. Use disposable accounts and keep private material outside Git.
3. Verify the same smoke test as for hosted dev. Also revoke a disposable client and confirm that
   it cannot use the host. Bring down the test services when done.

## Google sign-in

The account operator needs a Google OAuth desktop client, a Web client audience for Android ID
tokens and an Android OAuth registration for each actual package and signing certificate. Desktop
opens the system browser and exchanges a one-time authorization code with PKCE through the Worker.
Android gets a Google ID token using the Web audience returned by the Worker. The Worker verifies
the nonce and audience. Operator-only Google credentials and the dev account allowlist belong on
the server. A future release APK needs an Android OAuth registration for its package and its own
signing certificate fingerprint, separate from the debug certificate. For a Play-distributed
build use the certificate that signs the installed app.
[Android app signing](https://developer.android.com/studio/publish/app-signing)

## Deploy, verify and roll back

| Piece | Deploy | Verify and roll back |
| --- | --- | --- |
| Account API | Review the infrastructure plan and back up D1 before applying migrations. The main deployment workflow applies infrastructure, migrates dev D1 and deploys the dev Worker. | Check `/healthz`, sign-in, registration, host selection and revocation. Roll back the Worker to the last compatible version. D1 migrations have their own recovery procedure. |
| Relay | An operator rolls out the pinned relay image on the relay host and manages admission. | Check public TLS health, an allowed relayed request and rejection of a revoked or unlisted device. Restore the last working image and config if needed. |
| Clients | Build against the intended public service origins and sign with the platform's release identity. | Smoke-test a signed artifact with a disposable account before publication. If a build is bad, follow the platform's signed-release recovery process and avoid reusing a published version. |

## Before a public release with Koel Cloud

- Verify the production API, database, Google OAuth client and relay admission. A health
  check alone does not verify sign-in, device access or the relay path.
- Confirm the release workflow selects the production configuration with field diagnostics
  off. Run the [release checks](releasing.md#run-the-release-check-before-tagging).
- Android has no configured release signing key in these workflows. The maintainer needs to
  provision the signing identity, register its certificate for Google sign-in and verify an
  upgrade with the signed release APK.
- Before opening registration, verify account admission and revocation, quotas, monitoring and
  outage recovery with an end-to-end staging smoke test.

## Account authorization during Android input

Android caches a successful grant check for up to 30 minutes for the same account
session and selected host. An account or host change or an access denial invalidates the
cache. A passive keepalive uses only the Relay stream. The Android app passes network changes
to iroh so it can repair the existing path.
Android reuses its ordered, authenticated stream during input and for ten minutes after use
while the screen is on. It closes the session after about ten minutes with the screen off and
warms it on wake if Munia was recently used. It sends a lightweight keepalive at most once per
minute. The Cloud listener allows 12 minutes of application idle time for delayed ticks.
A request that may have been sent is never replayed automatically.

**Stay connected** is off by default. It starts an Android connected-device foreground service
for the selected speech host and requires notification permission. The ongoing notification
includes Disconnect. Android can suspend network access during Doze. The client resumes the
connection when the OS schedules it and uses no wake lock.

The host refreshes the grant list on explicit account and host events. For an unknown peer,
the authenticated handshake can trigger a bounded authorization lookup. An existing admitted
connection uses its in-memory grant. When the host refreshes its grants or revokes access, it
closes sessions for removed endpoints. A revocation from another device can take until the
host next refreshes.

Cloud uses one iroh endpoint with UDP and the configured relay. With no cached direct locators,
the phone makes first contact through the relay using the pinned host identity. Both devices use
QUIC address discovery (QAD on UDP 7842) and exchange candidates in the authenticated connection.
The selected route can change while that connection stays open. When direct UDP is unavailable,
iroh can continue sending through the relay. The apps keep external address lookup disabled.
Known LAN and Tailscale locators can assist later dials and are served on the authenticated
stream. The configured Cloud UDP listener uses the host's LAN port plus one.

Path-selection logs include the previous path, the new path and elapsed time since the watcher
started. A Tailscale address can provide a direct iroh path, even if Tailscale itself forwards
that traffic through a DERP relay.

Phone logs record connection and account time, QUIC upload enqueue time, request time and total.
Host logs record the listener, provider call durations and handler time after
the request frame arrives. QUIC enqueue time is a client-side measurement and excludes the
remaining transit time.

### Account API budget

App startup checks the account once. The host sends its role if it needs to
synchronize it and loads the current approved clients. Opening a device list
or changing host settings refreshes the directory on demand. The connection
itself indicates availability. The desktop keeps a Relay stream open and
uses Relay-only keepalives, without scheduled account requests.

Unknown peers must have a valid selection or approval before admission.
Their lookups are limited to 96 per host per 24-hour window and spaced at
least 10 seconds apart. The account service still validates signed-in devices
and revocations. Removing a device on the host refreshes the allowlist and
closes its connection. A change from elsewhere is picked up at the next
explicit host refresh or account check.

Use Munia Staging or the Relay Dev configuration to record each account API call
in its diagnostic log. An hourly summary groups completed calls by endpoint
and HTTP status. Status 0 means no HTTP response. The log also shows
`session-expired`, `polling-stopped` and `polling-resumed` when sign-in state
changes. The fields are limited to service activity and session state.

Update the account Worker to remove the presence gate before rolling out
these clients. Older clients can still send heartbeats. They may hide a new
host if they rely on its last heartbeat to decide whether it can be selected.


### Selected host offline

Desktop background status checks back off for 1, 2, 4, 8 and then 15 minutes
after the selected device cannot be reached. Focus and network-driven refreshes
use the same deadline. Retry and a take can attempt the connection immediately.
Passive probes do not ask the account service to refresh pairing grants.
The account sidebar reads local IPC status every 30 seconds as a fallback and
validates the profile once per sign-in in that view. The native host reconciles
the account at startup and on host state changes. Idle network scans do not
unconditionally read the Worker. An unknown incoming peer uses the existing
host authorization limit.
