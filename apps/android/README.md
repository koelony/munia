# Munia for Android

A native Kotlin app. In builds with Cloud integration enabled, Dictate and Translate
can use a paired device over Relay or Koelony Cloud. The floating bubble puts the text in other apps.

One recording lasts up to ten minutes. The app and the floating bubble show a countdown
in the final minute. Audio is sent in chunks of up to 28 seconds, then joined for a single
result, including any requested polishing or translation.

## What’s new on Home

Home shows one release at a time, newest first. The notes ship with the app and work offline.

For each release, add a `ReleaseNotes` entry at the top of
[`androidNews`](app/src/main/java/dev/munia/android/ReleaseNotes.kt). Use `version = null`
while the changes are under Unreleased. When you number the [changelog](CHANGELOG.md),
replace that `null` with the same `X.Y.Z`. Local builds that still carry a past release’s
version show “Unreleased” for pending notes. A new build version comes from
`BuildConfig.VERSION_NAME`.

Keep the changes short and add each line to both [English](app/src/main/res/values/news_strings.xml)
and [Cantonese](app/src/main/res/values-zh-rHK/news_strings.xml). Only include features
available in that build. Run `:app:testDebugUnitTest` to check the numbered entries against
the changelog and the source version, translations, feature availability and paging.

## Build

Use JDK 17 and Android SDK Platform 36. From this directory:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Its package is
`dev.munia.android`, with Android 13 (API 33) as the minimum and API 36 as the
target. Desktop build tooling is independent of Android.

### Cloud integration

`-PcloudIntegration=true` enables the `BuildConfig.CLOUD_INTEGRATION` flag in debug builds.
Standard debug and all release builds default to OFF. The isolated development command below
defaults to ON. Pass `-PcloudIntegration=false` to verify the OFF state with the same isolated
package. Release builds also need a named hosted environment to include Cloud integration.

Cloud-enabled builds include the floating bubble for both direct pairing and Koelony Cloud.
The bubble starts off. To use it, turn it on in Munia and grant Accessibility access in Android.
Recording also needs microphone permission.

OFF builds show Home, Dictionary, Appearance and Language settings, and About. Android voice input uses Relay, so the
voice onboarding, Devices settings, Account and floating bubble are unavailable in
this build. Gradle omits the account client, Relay JNI library, network access and related Android
components and permissions. The normal network-state permission remains for shared code.
Saved voice settings and onboarding progress remain available to
an enabled build of the same package.

### Koel Cloud development builds

Include `-PdiagnosticsLog=true` for dev, field tests and Munia Staging. Omit it for production.

```sh
./gradlew :app:assembleDebug -PisolatedCloudApp=true -PdiagnosticsLog=true
```

In this debug build, **Settings → Diagnostics** shares or clears a private log of timings and
errors. Startup and ongoing writes prune entries older than 24 hours. The files use at most
4.5 MiB total, including the share snapshot and its staging file. The log excludes speech
and transcript text. **Show onboarding again** opens step 1 and leaves your account,
paired devices and app settings in place.
Use `:app:verifyDebugDiagnosticsPackaging` and `:app:verifyReleaseDiagnosticsPackaging` to check
the APK for diagnostics code, its share provider and the Relay JNI library. The checks also
verify that only Cloud-enabled APKs declare the bubble services and microphone permissions.
The JNI log sink ships when both Cloud integration and diagnostics are enabled.

**Sign in with Google** is the enabled debug **Account** tab’s only sign-in action.
The first successful sign-in creates the account. Use `-PisolatedCloudApp=true` to install
the separate `dev.munia.android.clouddev` package. The isolated build also defaults to
Google-only sign-in. Add `-PagentTestLogin=true` to expose password sign-in and
registration under **Test login (agents)**.

The enabled debug build defaults to `https://api-dev.koelony.com` and
`https://relay-dev.koelony.com`. Set `KOEL_API_URL`, `KOEL_RELAY_URL`, or
`KOEL_RELAY_CA` as environment variables or as Gradle properties (for example
`-PKOEL_API_URL=...`). A Gradle property takes precedence over its environment variable.
`KOEL_RELAY_CA` takes a path to a public X.509 CA certificate in DER or PEM format.
Leave it unset to use WebPKI. The build bundles the certificate, so changing an endpoint
or CA requires rebuilding the APK.

For a local test Worker and TLS relay on the emulator host:

```sh
KOEL_API_URL=http://10.0.2.2:8787 \
KOEL_RELAY_URL=https://10.0.2.2:8443 \
KOEL_RELAY_CA=/path/to/relay-ca.pem \
./gradlew :app:installDebug -PisolatedCloudApp=true -PdiagnosticsLog=true -PagentTestLogin=true
```

Use disposable accounts on the local Worker. The app keeps sessions scoped to their API
origin and asks for sign-in again if an existing session cannot be matched to the build.
Upgrading ignores the old saved relay CA and removes the old URL preferences. Changing
the relay origin also invalidates the previous connection check.

#### When an update changes the service

Koel Cloud data on the device belongs to the API origin it came from. When an update points
the same package at another origin, such as a production build installed over a staging build
of Munia, the app starts that service signed out on first launch:

- A signed-in user is asked to sign in again. The session, cached profile, plan, device list,
  host selection, admission and connection checks are cleared.
- Account pairing gets a new device key, so the new service never sees the old registration.
- Cloud dictionary copies and their unsent edits are deleted. They were always kept per
  origin and account, so none could reach the other service.
- The local dictionary, direct Wi-Fi and Tailscale pairings and app settings stay. Direct
  pairings never use a hosted relay.
- A build without diagnostics deletes the diagnostics log an earlier build left behind.

The same happens on debug builds when `KOEL_API_URL` changes between installs.

### Builds for Google Play testers and production

Release builds include Koel Cloud only for a named hosted environment. Without
`-PkoelEnvironment`, a release build leaves Koel Cloud out even when `cloudIntegration` is set.

Three switches describe a release build:

- `-PkoelEnvironment` picks the **services**: `staging` or `production`.
- `-PappIdentity` picks the **app**, meaning its release package and name: `staging` for Munia
  Staging (`dev.munia.android.staging`) or `munia` for Munia (`dev.munia.android`). It defaults
  to `staging` with the staging services and to `munia` otherwise, so existing commands build
  the same apps as before.
- `-Pdistribution` picks **where people get it**: `ghos`, the default, for the open-source APK on
  GitHub, or `google-play` for Google Play. Gradle builds an app bundle only for `google-play`.
  In code, check `Distribution.current`. A `ghos` build links to the account site's plan page on
  the Account page and when the free Cloud words run out. A `google-play` build only says that Lite
  has unlimited words, because Google Play doesn't allow that link. `KOEL_APP_URL` overrides the account site address.

Production builds of Munia check for updates when they open. They read
`https://koelony.com/munia/android.json`, which names the newest release and, in `required`, the
oldest version still supported:

```json
{ "latest": "0.2.4", "required": "0.2.4" }
```

An older version than `latest` shows a card on Home. An older version than `required` shows a full
page, and the floating bubble asks to update before it records. A `google-play` build gets the
update from Play's in-app updates and shows either one only when Play has an update for that phone.
A `ghos` build opens the release page and doesn't contain Google's library. Without an answer,
Munia works as usual. Debug builds can set `-PMUNIA_UPDATE_URL`.

Set `MUNIA_ANDROID_VERSION_NAME` to the release line's `X.Y.Z` and `MUNIA_ANDROID_VERSION_CODE`
to a positive integer up to 2100000000. Use Gradle properties (`-P`) or environment variables
with the same names. Properties take precedence. These settings affect release APKs and bundles
only. Debug builds and local builds without overrides keep the source defaults (currently
`0.1.0` and `1`). Allocate a [new code per upload](../../docs/releasing.md#android-apk-and-play-bundle-releases)
for each package. The commands below use example versions.

```sh
# Munia Staging (dev.munia.android.staging): staging services, full diagnostics. Install it directly.
KOEL_GOOGLE_WEB_CLIENT_ID="$STAGING_WEB_CLIENT_ID" ./gradlew :app:assembleRelease \
  -PcloudIntegration=true -PkoelEnvironment=staging -PdiagnosticsLog=true \
  -PMUNIA_ANDROID_VERSION_NAME=0.1.0 -PMUNIA_ANDROID_VERSION_CODE=2

# Munia (dev.munia.android): production services, no diagnostics. Every Play track.
KOEL_GOOGLE_WEB_CLIENT_ID="$PRODUCTION_WEB_CLIENT_ID" ./gradlew :app:bundleRelease \
  -PcloudIntegration=true -PkoelEnvironment=production \
  -Pdistribution=google-play \
  -PMUNIA_ANDROID_VERSION_NAME=0.1.0 -PMUNIA_ANDROID_VERSION_CODE=2

# Munia for GitHub: production services, no diagnostics, with the link to plans and credits.
KOEL_GOOGLE_WEB_CLIENT_ID="$PRODUCTION_WEB_CLIENT_ID" ./gradlew :app:assembleRelease \
  -PcloudIntegration=true -PkoelEnvironment=production -Pdistribution=ghos \
  -PMUNIA_ANDROID_VERSION_NAME=0.1.0 -PMUNIA_ANDROID_VERSION_CODE=3
```

The Munia Staging identity, the default with `-PkoelEnvironment=staging`, names the app
**Munia Staging** and adds the `.staging` package suffix to release builds, so it installs
next to Munia with its own data and sign-in. It has a dark icon. Debug builds with
`isolatedCloudApp` are **Munia Dev**, with the same dark icon.

Sign `app/build/outputs/bundle/release/app-release.aab` with the matching upload key.
Munia Staging doesn't go to Google Play. Install its APK directly, signed with the staging app
signing key, with a code at least as high as the installed build. Testers need a place on the
staging sign-in allowlist.

- `koelEnvironment` is `staging` or `production`. It sets the default origins
  (`api-staging`/`relay-staging` or `api`/`relay` on `koelony.com`). `KOEL_API_URL` and
  `KOEL_RELAY_URL` can still override them, with HTTPS only.
- `appIdentity` is `munia` or `staging`. Gradle refuses `appIdentity=staging` without the
  staging services, so Munia Staging never reaches production.
- `KOEL_GOOGLE_WEB_CLIENT_ID` is required for both. It is a web client that the environment's
  Worker accepts. Only dev builds have a built-in default. Google registers each package and
  signing certificate in one Cloud project, so the web client must come from the same project
  as the app's Android clients: Munia uses the production project's web client on every
  service, and Munia Staging uses the dev and staging project's. Gradle refuses a release
  that mixes them.
- Every Cloud build that isn't on production shows **Staging service** or **Dev service**
  under **About**, in English and Traditional Chinese (Hong Kong), and a **Dev** label beside
  the app name. Production builds leave out
  that code and its strings, and `verifyReleaseDiagnosticsPackaging` fails if they appear.
- Test logins, emulator HTTP, `KOEL_RELAY_CA`, and the `munia-preview` links stay in
  debug builds. A production build fails if `-PdiagnosticsLog=true` is set.
- Register each app's Play app signing and upload certificates with Google OAuth for its
  package, in that app's Google Cloud project. See
  [Android testing on Google Play](../../docs/releasing.md#android-testing-on-google-play).
- Check a build with `:app:assembleRelease :app:verifyReleaseDiagnosticsPackaging`, using the
  same properties.
- Play signs installed copies with its app signing key. An APK you sign locally with the
  upload key can't update a copy installed from Play, so testers get Munia from Play.

Run the JVM and connected Android suites with Cloud integration enabled:

```sh
./gradlew :app:testDebugUnitTest :app:connectedDebugAndroidTest -PisolatedCloudApp=true
```

For an agent login or local-service build, pass the matching expected values with
`-Pandroid.testInstrumentationRunnerArguments.expectedAgentLogin=true`,
`-Pandroid.testInstrumentationRunnerArguments.expectedApi=...`,
`-Pandroid.testInstrumentationRunnerArguments.expectedRelay=...`, and
`-Pandroid.testInstrumentationRunnerArguments.expectedRelayCa=true` when bundling a CA.
The tests exercise the deployment settings without contacting either service.

## Choose where Munia runs

With Cloud integration enabled, sign in and select **Koelony Cloud** under **Settings → Devices**
to send recordings and text there for speech recognition, Polish and Translate. No computer
is needed. Signing in alone does not change the selection. Direct pairing still works without
an account. After a hosted session ends, choose again before recording. A saved direct pairing
remains available in Settings.

The client checks capabilities at selection and sends WAV chunks and JSON tasks to
`POST /inference/v1/host` on the configured account origin. It only includes the recording’s
dictionary snapshot after an explicit capability reply: words and pronunciations with the audio,
and corrections as well with text tasks. The client keeps speech
receipts in memory for this recording so that Polish and Translate can continue the same
dictation. If the receipt is missing or expired, Munia keeps the raw text. Requests are never
replayed. Backoff applies to later work. Hosted diagnostics contain only states, outcomes and
timings.

## Account membership

Account shows the signed-in person's plan and a single usage summary. Free shows remaining
words for the current Hong Kong week. Lite shows the last seven Hong Kong calendar days
when the server reports that count. Renewal and end dates come from the session profile.
These details never decide whether a voice request is allowed.

## Account API traffic

An enabled debug app checks its saved session once when the app starts. It loads the
device directory when the user opens Account or the host picker. A listed host
may be offline. Selecting it probes the actual Relay connection. Speech and
translation reuse the connection, and a checked selection is cached for 30
minutes. A rejected admission can recheck the selection once.

While a paired account device is selected, the app keeps one session to it open, screen on or off,
with a keepalive each minute. Keepalives and redials use the transport and Relay only, without
calling the account API. A dropped session is redialled at once, then after 1, 2, 4 and up to 15
minutes while the host stays unreachable. Screen and network changes respect the wait after an
unreachable host. Retry, starting a take and reopening the bubble connection card can check
immediately. The connection card shows the time until the next automatic check. Stay connected
adds only the status notification. An unauthorized session requires sign-in. Throttled calls
observe `Retry-After` or use exponential backoff. Diagnostics record API endpoint names, status
and duration. An hourly line groups the totals by endpoint and HTTP status, including an empty
hour. Status 0 means no HTTP response. The app logs when an expired session stops account traffic
and when sign-in restores it. In a build with diagnostic capture, these same events appear in the
exported diagnostics file.

Update the account Worker to support stale host presence before rolling out this
build. Run the new Android build alongside the event-driven desktop host.

## App and floating bubble

On first launch in a Cloud-enabled build, grant microphone access, then connect over Koelony Cloud
or scan a Relay pairing code. Setup then explains the Accessibility access the floating bubble
needs and shows how to use it. **Not now** skips it. The app remembers
your place when you open Android settings. If you skip the connection, Home offers a link to
connect later. **Try voice input** and **Language settings** are available once the microphone is
allowed and a processing location is selected. Below that, **Use in any app** has **Open floating
bubble**. It shows the bubble's live state and opens the Accessibility
disclosure before system settings if needed. Tap **Dictate** or **Translate** in the app to start
capture, then stop or cancel. While recording, a red dot, the elapsed time and an input meter show
that audio is arriving. A take that stayed near silence is flagged as very low input.

Munia checks every recording for speech on the device before it sends anything, except in Hold to talk
with live text, where the audio goes out while you speak. The check uses the desktop app's FireRedVAD
network, which goes by the sound and not by its level, so a soft voice or a voice in a noisy place counts
and noise alone doesn't. If nothing was heard and nothing was sent, Munia says so.
Other people talking nearby still count as speech. If the check can't run, or takes more than two
seconds, a loudness check decides instead. To measure your own recordings, put 16 kHz mono PCM16
WAVs in a folder and run
`MUNIA_BENCH_SPEECH=/path/to/folder ./gradlew :app:testDebugUnitTest --tests '*SpeechDetectorTest' --rerun`.
`SpeechCheckDeviceTest` logs the time it takes on a device.

**Words and speed** on Home counts the words you dictated into other apps with the floating
bubble, and shows your speaking speed after 10 seconds of dictation. Each Chinese character is one
word. Munia keeps totals only, on the device: no text, no app names and no times of day. **Reset**
clears them. The rules are in the plan
[android-words-and-speed](../../docs/plans/2026-12-22-android-words-and-speed/index.md).

**Settings → Appearance** applies System, Light or Dark to both the app and the bubble.

**Settings → Language** offers Follow phone (the default), English and 廣東話 (Hong Kong
Cantonese in Traditional Chinese). Android saves the choice as the app language, so you can
also change it in Android’s app settings. It applies to the app, floating bubble, scanner and
notifications. Follow phone uses Android’s language matching. Traditional Chinese locales
such as Hong Kong and Taiwan match the Hong Kong translation. Simplified Chinese and other
unsupported languages fall back to English when there is no other matching language.

**Translation languages** stores the default target and language bookmarks
by locale tag, independently of the app language, input method and OS locale. The
Translate practice shows the selected target. **About** links to
the public project and its resources.

Home requests Android microphone permission during setup. The bubble requests it when recording is
requested. Capture is mono PCM16 at 16 kHz. As on desktop, a recording can run for up to 10
minutes (the desktop Auto limit in `apps/desktop/src-tauri/src/stt/capabilities.rs`). One-off
notices appear at 60 and 10 seconds remaining, and capture stops 250 ms before the limit. Samples
stream to a WAV file in app-private cache instead of memory. The limit shrinks when free storage,
less a 64 MiB reserve, cannot hold a full take, and capture does not start with under 5 seconds of
space. The screen stays on while recording. The file is deleted after each take, on cancel, when
the surface closes during capture, and on the next launch after a crash. The bubble
hides in password fields. Dictate and Translate ask you where to
run if no location is selected.

**Auto Stop** is off by default. Turn it on in **Settings → Floating bubble** to finish dictation
or translation after four seconds of quiet. This applies when you tap or swipe the bubble. The
phone measures the pause from microphone samples, including silence at the start. Speaking
again restarts the wait. In noisy surroundings you can still tap to finish at any time.

**Hold to talk** records while the floating bubble is held still, and finishes on release. A tap still
starts and stops a normal recording. Quick text from speech recognition appears in the text field as you
speak. After about a second of quiet following clear speech, the current phrase can settle: it no longer changes, and its audio isn't sent
again. Words that can still change are underlined on the card beside the bubble. After release the last part
is transcribed. **Settings → Floating bubble → Hold-to-Talk with polishing**, off by default, then
polishes the whole text once and replaces it.

On Koelony Cloud the audio goes out over a live connection while you speak, and only the finished transcript
counts. If the service doesn't offer that, or the connection fails, the recording is transcribed like any
other and the text comes on release. The `outcome` in the `Live text` log line gives the reason.

With live text the service decides whether there were words, because it hears the audio anyway. Otherwise
the device checks for speech as for any other recording. The `No words` log line gives the reason when
nothing was transcribed: `app_check`, `service`, `too_short` or `no_signal` (a muted microphone), with the
sound levels.

Once Hold to talk starts (after 300 ms held still), moving the finger 48 dp away drops the speech, takes the
quick text out again, leaves the bubble where it is and shows "Cancelled". To move the bubble, pull it before
Hold to talk starts or use its accessibility actions. The `Bubble hold`, `Quick text` and `Live text` log lines show the
timings. See plan [hold-to-talk](../../docs/plans/2026-12-27-hold-to-talk/index.md).

## Dictionary

Open **Dictionary** from the bottom navigation bar and choose **Words** or **Corrections** under
**Personal**. Use the fields below search to add a word with an optional pronunciation, or enter the
original phrase in **Replace** and the replacement in **With**. Tap an existing entry to edit or
delete it. Undo restores the last deletion on this page. Personal stays on. New presets can be
switched off. Search includes inactive sets.

Editing works offline. Munia atomically replaces a versioned JSON file in
Android’s private `noBackupFilesDir`, outside cloud backup and device transfer. An unknown
format or unreadable file is left alone.

A recording takes one snapshot. Only hosts that advertise dictionary support receive it. Munia uses local entries first, then cloud entries.
Personal comes before editable presets in each dictionary. Polish and Translate
requests are limited to 200 words, 100 corrections and 8 KiB of UTF-8 JSON. Pronunciations of
those words use the space that is left, for hosts that advertise `pronunciations`. Speech requests
carry up to 40 words with their pronunciations, for Koelony Cloud and for paired hosts that
advertise `speech_dictionary`, which they do while they run Qwen3-ASR.

### Optional cloud dictionary

**Local** is always available and is the default when opening Dictionary. In Cloud-enabled
builds, sign in and turn on **Use cloud dictionary** to use this account’s entries too.
Both lists apply to recordings regardless of which list is open for editing. The first
enabled spelling or correction for a phrase wins, with Local ahead of Cloud.

Select **Local** or **Cloud** before adding or changing words, corrections or presets.
**Copy to Cloud Personal** in a local word or correction editor adds
an independent copy to the account’s Personal list. Enabling or refreshing never uploads
or replaces the local dictionary.

**Refresh** checks for changes now. Cloud edits are saved offline and normally sync two
seconds after editing stops. Sync also runs at startup, when Dictionary opens, on
reconnection and at most once every five minutes when returning to the foreground. It
uses the same authenticated Connect client and rate-limit backoff as Account.

Turning Cloud off, signing out or changing accounts removes cloud entries from use.
Pending cloud edits stay with their account and resume when enabled again. **Delete from
account** asks for confirmation, removes that cloud dictionary and turns Cloud off. A
reset from another device also turns Cloud off. Local entries are unaffected. If this device
had unsynced cloud edits at the time of a remote reset, turn Cloud back on and choose
**Restore pending cloud edits** to recover them. They stay out of use until then.

The version 3 file keeps the local list separate from each account’s cache and sync
checkpoint. Version 1 and unsynced version 2 lists stay local. An active version 2 sync
moves the old list and pending changes into the matching account’s cache. For an inactive
checkpoint, unchanged synced entries stay private to the previous account and subsequent
device edits stay local. Cloud-off builds preserve the caches while editing Local and
exclude the sync client.

## Pair a device

In **Settings → Devices**, scan the QR code from Relay on the other device, or open
**Pair manually** and paste the full copied pairing code. The optional IP address and
port field selects an address
already in that code. For a version 2 code, approve the request on the other device.
For a version 1 code, use **Copy this device’s Endpoint ID** and approve that ID there.

**Test connection** checks whether the paired device admits this one. When an approved
Koel Cloud pairing is available, **Force relay** uses it for Dictate and Translate.
Turning it off restores the selected direct pairing.

Page titles and the wordmark use Chiron GoRound TC 700, converted to TTF from
`apps/desktop/src/brand/fonts/goround-latin-700.woff2`. Its SIL Open Font License
ships in `assets/licenses`.

The launcher image is copied from `apps/desktop/src-tauri/icons/icon.png`,
rendered from `apps/desktop/src/brand/munia-art.json` by
`apps/desktop/scripts/render-brand-svgs.mjs`.

The top-level tabs share a branch and perched Munia in the trailing space
of the app header. The branch comes from `apps/desktop/src/components/HomePage/HomeScenery.tsx`,
the perched geometry comes from `apps/desktop/src/brand/MuniaFinch.tsx`, and the
wing poses come from `finch.css`. Munia flies in once and stays perched across
tab changes. Three faint Koels pass below the page headings in staggered lanes using
the desktop flock geometry. The flock pauses when the activity or tab layer
is hidden. With system animation disabled, only the branch and perched Munia
show. Android day/night swatches follow `palette.css` and `finch.css` in the same
desktop brand directory.
Munia's eye is neutral in both themes and its beak stays Koel Red. The Koel
mascot's separate artwork retains its own palette.

The T3 Android emulator may start with `-no-audio`. Low-input samples on that
emulator can verify recording and stop controls, while intelligible speech
capture needs an audio-enabled test device.
