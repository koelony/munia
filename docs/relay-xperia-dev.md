# Xperia acceptance with Munia Dev Relay

The isolated **Munia Dev Relay.app** uses bundle ID `dev.koelony.munia.relay-dev`, its
own app data directory, and the `Munia Dev Relay` Keychain service. It accepts
explicitly approved device Endpoint IDs over direct LAN QUIC. The Host uses the
copied active OpenAI-compatible PC **Speech** preset, language hint and existing
Munia speech provider. The response is the Speech transcript. For Translate the phone collects all chunk transcripts in recording order, then sends one
UTF-8 JSON request, for example `{"v":1,"kind":"translate","text":"Good morning","target":"fr"}`.
The host returns raw translated UTF-8 text. Source language is inferred. Version 1 accepts
only these four fields and a nonblank transcript. The frame limit is 1 MiB. Android's
`yue-Hant-HK` and `zh-Hant` select desktop profiles `zh-Hant-HK` and `zh-Hant-TW`.
RIFF requests continue to use the existing Speech handler. Both operations share admission
and inference limits. An invalid request, disabled AI polish or failed provider returns a
Relay handler failure. The host uses the AI preset and translation settings loaded when the
listener starts. Restart the listener after changing them.

## Build and open

The desktop manifest pins public KoelRelay v0.1.0 at `e8b6ee5fc3c4b8784c1200b83558525378f67fb0`.
See [the local override](koel-cloud.md#work-on-munia-and-koelrelay-together)
when working on both projects. The Speech protocol remains compatible with the original
Android POC.

```sh
cd apps/desktop
npm ci
npm exec -- tauri build --debug --bundles app --features relay-dev,relay-dev-logs \
  --config src-tauri/tauri.relay-dev.conf.json --no-sign --ci
app="$PWD/src-tauri/target/debug/bundle/macos/Munia Dev Relay.app"
codesign --force --sign - "$app"
codesign --verify --strict "$app"
cd ../..
```

Include `relay-dev-logs` in Relay Dev debug builds for development and field tests.
Isolated UI previews write to a bundle-ID subdirectory when this feature is enabled.
See [desktop log paths](koel-cloud.md#desktop-diagnostics-for-dev-and-field-tests).
Leave both Relay Dev features out of release builds.

The config copy reads the installed stable bundle's settings file and accepts the
active PC Speech preset. The script copies app preferences and onboarding state into
the new namespace. It disables auto-launch, auto-update, hands-free recording and
typing stats in Dev. The test bundle skips startup shortcut registration. The PC Speech
server accepted the independent probe without a Keychain credential. Models, history,
dictionaries and other user data live in separate files.

With the test bundle closed, pass the Xperia's full public Endpoint ID and the Mac's
concrete Wi-Fi IP. The command copies the original POC Host identity into the
Relay Dev data directory with owner-only permissions. This preserves the public pin and lets the app read its
own identity without needing access to the checkout in Documents.

```sh
python3 scripts/prepare-relay-dev.py \
  --bind-ip "$mac_wifi_ip" --port 42179 \
  --client-id "$xperia_endpoint_id" --identity .relay-poc/host.key
open "$app" --args --open-relay
```

In the app sidebar, open **Relay**. Confirm the Mac’s private Wi-Fi IPv4 address
and UDP port, then turn **Relay Host** on. New configurations start Off. The
existing Xperia setup retains its identity and approval. Pass `--enable` to
`prepare-relay-dev.py` if the Host should start when the bundle opens. To pair another device,
paste its public Endpoint ID in **Approved devices** and select **Approve device**. The running Host applies approvals immediately. Turning the switch off closes the listener and its sessions.
Check for `Relay Dev LAN ready` in `~/Library/Logs/Munia Dev Relay/munia.log`
when troubleshooting the bind. Development logs keep a maximum of 10 MiB across the
active and rotated files. Startup and ongoing writes remove entries past 24 hours.

## Relay pairing and client import

Open **Relay** and keep the Host on. On the same Wi-Fi, scan its QR or paste
**Copy configuration** in the client. Tap **Request connection** on the client.
The Mac brings up an approval dialog showing the device name, the first 12 hex
characters of its public Endpoint ID, and a six-digit confirmation code. Compare
the code to the client’s code, then choose **Allow** or **Deny**. Allow saves the
authenticated client’s Endpoint ID, device name, platform and approval date.
The **Approved devices** list shows those details with the device fingerprint.
**Remove** revokes admission and blocks future speech jobs on any already-open
session. Older ID-only approvals appear as **Unnamed device**.

The QR and copy field contain the same UTF-8 JSON object. Version 2 has these fields:

| Field | Value |
| --- | --- |
| `version` | Integer `2` |
| `transport` | String `lan` |
| `locator` | Private IPv4 address and nonzero UDP port |
| `hostEndpointId` | Pinned 64-hex public Endpoint ID |
| `pairingToken` | 16 random bytes as 22 unpadded base64url characters |
| `hostName` | Mac display name |

A token lasts five minutes or until its first successful approval. Opening the
Relay page or selecting **New QR code** rotates the token and expires any
pending request. The Host holds one pending request and rate-limits prompts to
one every three seconds. Denial and timeout leave an otherwise valid token usable.

### Pairing wire format

Connect to the pinned Host using iroh on the same LAN socket, with the
`koel-relay/pair/1` ALPN and the client’s existing Ed25519 identity. Open a single
bidirectional stream. Each direction carries a four-byte big-endian length
(1–1024), that many UTF-8 JSON bytes, then QUIC FIN.

- The client sends `{"token":"<pairingToken>","deviceName":"Phone","platform":"android"}`,
  finishes its send half immediately and keeps the receive half open for up to
  70 seconds. The trimmed display name must contain 1–64 Unicode characters,
  excluding control and bidi-override characters. Platform is 1–32 ASCII
  alphanumerics or hyphens.
- The server uses the peer identity from the authenticated QUIC connection. It
  replies with a JSON object containing one `status` field whose value is
  `approved`, `denied`, `expired`, `invalid_token`, `busy` or `error`.
  Pairing has up to 60 seconds for consent, bounded by the expiry of the token.
  Malformed frames and overloaded transports may close without a JSON reply.
- For the confirmation code, hash the raw 32-byte Host public key, raw 32-byte
  client public key and decoded 16-byte token in that order with SHA-256. Read
  the first four digest bytes as an unsigned big-endian integer, take modulo
  1,000,000 and format as six zero-padded ASCII decimal digits.
- On approval, open a new speech session on the existing `koel-connect/1`
  protocol. Send canonical PCM16 mono 16 kHz RIFF/WAVE, up to 30 seconds.
  The outcome contains UTF-8 transcript bytes.

For manual pairing, paste the short link from **Connect a device** into the IP
field. The host uses a temporary endpoint for the short code. After approval,
clients connect to the host's persistent identity. Previously approved devices
can still use their saved host identity for Speech sessions.

### Continuous dictation and chunk budgets

Android records continuously and cuts at silence into chunks of at most 28 seconds.
Each chunk is a complete WAV. The Mac accepts WAVs up to 30 seconds. A 30-second
chunk is 960,044 bytes including its WAV header, with another six bytes for
the KoelRelay framing header. The frame payload ceiling stays at 1 MiB.

Keep one in-flight chunk per admitted speech session. To overlap two requests,
the client opens two sessions with the same approved Endpoint ID. Reconnect
a session after the Host’s idle limit closes it. The Mac
allows two speech jobs total, one active and one queued. Extra requests fail
through the existing handler-failure response. Match responses to the local
chunk/request that sent them and stitch in recording order. The phone owns the
15-minute soft session cap and recording rollover. The Mac has no absolute
session duration.

| Limit | Current budget |
| --- | --- |
| Connect / Hello–Ready | 10 seconds |
| Host wait for and read one incoming request frame | 120 seconds |
| Host handler including queue | 210 seconds |
| Relay Speech HTTP attempt | 90 seconds |
| Active Speech job including HTTP retries, response and decode | 100 seconds |
| Host response frame write | 30 seconds |
| Client upload through reply | 240 seconds |

Timed-out HTTP uploads are not retried by Relay. Fast server failures and
format compatibility fallback use the remainder of the active job budget.
Clients should align any outer timeout with the native request limit and
allow additional time if they include admission.

The existing KoelRelay E2E APK can use the same locator and Host pin as separate
manual fields. With both devices on Wi-Fi that allows peer traffic, record a new
sentence such as “The library closes at seven this evening.” Confirm the client
reports Direct and shows the spoken text. A completed Speech upload creates a
`PC Speech response` event with the device public ID, size, timing and transcript
length. Host diagnostics omit the Speech endpoint, credentials and transcript.

To close the test Host, use the Relay switch or quit **Munia Dev Relay**. App
exit closes the listener and preserves the last switch preference.

### Mac-only verification

The LAN lifecycle regression test uses temporary identities and a separate
loopback HTTP stub. It exercises a bind collision, unapproved admission,
approval, 28- and 30-second synthetic chunks, two overlapping sessions,
shutdown, port release, and re-enable with the same Host pin. Set
`MUNIA_TEST_SLOW_CHUNK_SECONDS=31` to delay one of the overlapping replies. It runs independently of the copied PC Speech settings.

```sh
cd apps/desktop
MUNIA_TEST_LAN_IP="$(ipconfig getifaddr en0)" \
  cargo test --locked --manifest-path src-tauri/Cargo.toml \
  --features relay-dev --lib relay_ -- --include-ignored
npm exec -- vitest run src/components/__tests__/RelayPage.test.tsx
```

The Mac LAN test confirmed the port was available immediately after Off and the
same Host pin worked on re-enable. macOS Vision decoded the local QR image to
the exact configuration bytes used by the copy action.

## Earlier Xperia acceptance

- The configured PC Speech preset independently transcribed the Cantonese WAV
  fixture with HTTP 200 in 343 ms.
- The paired physical Xperia sent a 183,724-byte WAV over the LAN to the Dev app.
  The configured PC Speech provider completed in 289 ms and returned 22 UTF-8
  transcript bytes. These measurements come from the Dev Host.
- A second recording from the Xperia microphone captured 6.500 seconds. The
  Android app reported `Some(Direct)` and displayed the transcript after
  713 ms. The matching 208,044-byte WAV reached Munia Dev, where PC Speech
  completed in 325 ms and returned 33 UTF-8 bytes.
- A Mac client using a different Endpoint ID received `Unauthorized` before
  uploading any audio.
- The Dev bundle build, ad-hoc signature verification, formatting check and both
  WAV validation tests passed.

With **Allow connections over Tailscale** enabled and a local tailnet address detected,
the UDP socket listens on all IPv4 interfaces. Only authenticated, allowlisted endpoints
are admitted to speech and translation. Pairing still requires the token and host approval.
The QR retains the primary Wi-Fi locator and adds the Tailscale address in the optional
`extraLocators` array. Older clients use Wi-Fi.
