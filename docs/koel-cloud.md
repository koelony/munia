# Koel Cloud setup and deployment

Koel Cloud is optional. Default desktop builds run locally or use providers configured
by the user. In a development build with Cloud integration enabled, devices can also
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
and corrections as part of a request.

When upgrading with sync enabled, the previously shared dictionary stays with its
account, including edits waiting to sync. New local entries start in a separate list.
A dictionary that has never synced stays local.

## Environments

Hosted dev is the only live Koel Cloud environment. Its account API and HTTPS relay answer
`/healthz`. The dev relay restricts connections to an operator-managed list. Staging and production
have health-only account Worker entry points, no attached account hostname and no deployed relay.
Local development runs a separate account Worker and TLS relay with disposable state. Keep local
tests separate from hosted dev accounts and device registrations.

## Build settings

Set these before building. The origins are public configuration embedded in the builds. They do
not belong in an app secret. Never put a credential in a URL or pass a private key to the client
build. The client app does not ship with a server secret. User sessions and device keys are created
at runtime. The optional relay CA certificate is public trust material, not its signing key.

| App | Setting | Default | Example and where it is read |
| --- | --- | --- | --- |
| Desktop | Cloud integration | OFF in standard and production builds | Use `--debug --config src-tauri/tauri.relay-dev.conf.json`. The overlay enables Cargo's `cloud-integration` feature, selects Vite's `cloud-integration` mode, and uses an isolated bundle identity. |
| Desktop | `relay-dev-logs` | OFF | The Relay Dev overlay enables file diagnostics for debug builds, including isolated field-test previews. |
| Desktop | `VITE_KOEL_API_URL` | `https://api-dev.koelony.com` | `http://localhost:8787` for a local Worker. Vite compiles it into `cloudAccount.ts`; the frontend sends it to the native account command. |
| Desktop | `VITE_KOEL_RELAY_URL` | `https://relay-dev.koelony.com` | `https://localhost:8443` for a local TLS relay. Vite reads it in `cloudAccount.ts`, and Rust reads it at compile time as the relay fallback in `relay_client.rs`. Export it for both builds. |
| Desktop | `VITE_AGENT_TEST_LOGIN` | Unset | Set to `1` to expose the password test forms in `AccountPage.tsx`. Leave it unset for Google sign-in. |
| Android | `cloudIntegration` | OFF in standard debug and release builds | Use `:app:assembleDebug -PisolatedCloudApp=true -PdiagnosticsLog=true` to enable Cloud integration in an isolated development build. The Gradle property overrides the debug default. |
| Android | `koelEnvironment` | Unset (dev origins in debug, Cloud left out of release) | `staging` or `production`. Required for Koel Cloud in a release build. Selects that environment's API and relay origins. See [Builds for Google Play testers and production](../apps/android/README.md#builds-for-google-play-testers-and-production). |
| Android | `KOEL_GOOGLE_WEB_CLIENT_ID` | The dev web client, only without `koelEnvironment` | The Google web client of the target environment. Gradle writes `BuildConfig.GOOGLE_WEB_CLIENT_ID`. |
| Android | `KOEL_API_URL` | `https://api-dev.koelony.com` | `-PKOEL_API_URL=http://10.0.2.2:8787` for the emulator's host. Gradle writes `BuildConfig.KOEL_API_URL`. Use HTTPS for hosted origins. The loopback and emulator-host HTTP origins are for local tests. |
| Android | `KOEL_RELAY_URL` | `https://relay-dev.koelony.com` | `-PKOEL_RELAY_URL=https://10.0.2.2:8443` for the local TLS relay. Gradle writes `BuildConfig.KOEL_RELAY_URL`. A relay origin must use HTTPS. |
| Android | `KOEL_RELAY_CA` | Unset; use WebPKI | `-PKOEL_RELAY_CA=/path/to/test-ca.der`. Gradle bundles the public X.509 CA in the debug resources. PEM and DER are accepted. Hostname checks remain enabled. |
| Android | `isolatedCloudApp` | Absent; application ID `dev.munia.android` | `-PisolatedCloudApp=true` adds the debug suffix `.clouddev`. This also defaults Cloud integration to ON. This app has separate data and a separate Google client registration. |
| Android | `agentTestLogin` | False | `-PagentTestLogin=true` exposes password test forms through `BuildConfig.AGENT_TEST_LOGIN` in the debug account screen. |

An Android `-P` setting takes precedence over the corresponding environment variable for the three
`KOEL_*` settings. The settings are read in Android's `apps/android/app/build.gradle.kts`. Rebuild
to change an origin or an Android CA. Desktop can read a private test relay's public CA at runtime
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

Select the Relay Dev Tauri configuration and build with `--debug` for development and field
tests. The overlay enables Cargo's `cloud-integration` feature, which uses the existing
`relay-dev` implementation, and Vite's `MUNIA_CLOUD_INTEGRATION` define. It also enables
`relay-dev-logs`, including for bundles with a `…relay-dev.ui-preview` or
`…relay-dev.ui-preview.*` identifier. Use the standard Tauri configuration for releases.
With the standard configuration, Account, Relay, device pickers and Cloud onboarding are
hidden. Native Relay startup, monitoring and IPC commands are compiled out.

Relay Dev writes Speech, Polish and account timings, the chosen route and path changes,
and host start and stop events with their causes. Standard Relay Dev bundles use
`~/Library/Logs/Munia Dev Relay/munia.log` on macOS and `%LOCALAPPDATA%\Munia Dev\Logs\munia.log`
on Windows. For an isolated preview, look for the same filename one level deeper in the
bundle-ID subdirectory. The Relay bundle identifier is `dev.koelony.munia.relay-dev`.
For a field preview that needs the existing Relay Dev account and provider credentials, launch
with `--reuse-relay-credentials`. UI previews use temporary credentials by default.
Development logs keep at most 10 MiB across the current file and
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

## Build against a local Worker and relay

This setup needs access to the private Koel Cloud checkout and Docker.

1. In Koel Cloud run `bun install --frozen-lockfile`. Prepare and seed disposable login data as
   shown in the [local account README](https://github.com/koelony/koel-cloud/blob/main/services/account/README.md).
   From `services/account`, run `bunx wrangler dev --env local --local --port 8787`.
2. Run the [TLS Compose setup](https://github.com/koelony/koel-cloud/blob/main/services/relay/README.md#local-account-integration)
   with an operator-provided test certificate and machine credential. Set `RELAY_ACCESS_TOKEN`
   for Compose and in the Worker's ignored local variables file. Leave `RELAY_ENDPOINT_IDS`
   unset for a test of registered-device admission. Start from `services/relay` with
   `docker compose -f compose.yaml -f compose.tls.yaml up --build --wait`. The certificate must
   cover the names or loopback addresses the clients use. Match ports to the Compose and Worker
   settings if the example ports are in use.
3. For desktop, export `VITE_KOEL_API_URL=http://localhost:8787`,
   `VITE_KOEL_RELAY_URL=https://localhost:8443` and `VITE_AGENT_TEST_LOGIN=1`. Put a copy of the
   public CA in DER format in the isolated Relay Dev data directory as `relay-ca.der`. Build the
   debug app and sign in under **Test login (agents)**.
4. For an Android emulator, build from `apps/android` with
   `./gradlew :app:assembleDebug -PisolatedCloudApp=true -PagentTestLogin=true -PKOEL_API_URL=http://10.0.2.2:8787 -PKOEL_RELAY_URL=https://10.0.2.2:8443 -PKOEL_RELAY_CA=/path/to/test-ca.der`.
   Include the diagnostics switch from the [Android build guide](../apps/android/README.md#koel-cloud-development-builds).
   This uses the emulator host's loopback services. An actual device needs a reachable HTTPS
   service with matching TLS. Use disposable accounts and keep private material outside Git.
5. Verify the same smoke test as for hosted dev. Also revoke a disposable client and confirm that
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

The [private deployment guide](https://github.com/koelony/koel-cloud/blob/main/docs/deployment.md)
covers operator access, credentials, backups, migration recovery and infrastructure details.

## What still blocks a public release with Koel Cloud

- A production account API with its own domain, database, OAuth setup and supported rollout is
  still needed. A health-only Worker does not provide sign-in or device APIs.
- A production relay with TLS, monitoring and account-driven admission is still needed. Hosted
  dev uses a manual list, even for devices registered with the account API.
- The current client configurations enable Koel Cloud for debug builds. Releasing clients with
  the integration requires production build settings and service origins.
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

Build desktop with the Relay Dev configuration to record each account API call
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
