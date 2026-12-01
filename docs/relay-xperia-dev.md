# Xperia acceptance with Munia Dev Relay

The isolated **Munia Dev Relay.app** uses bundle ID `dev.oratype.mac.relay-dev`, its
own app data directory, and the `Munia Dev Relay` Keychain service. It accepts
explicitly approved device Endpoint IDs over direct LAN QUIC. The Host uses the
copied active OpenAI-compatible PC **Speech** preset, language hint and existing
Munia speech provider. The response is the Speech transcript. The copied AI Polish preset remains
available in Settings and is outside the Relay request path.

## Build and open

From the repository root, build in the desktop directory with the sibling KoelRelay checkout at
`2ac02de737c4923cbc05629ab1b30d5b3ada1a51`. The renamed crate preserves wire
compatibility with the Android POC.

```sh
cd apps/desktop
npm ci
npm exec -- tauri build --debug --bundles app --features relay-dev \
  --config src-tauri/tauri.relay-dev.conf.json --no-sign --ci
app="$PWD/src-tauri/target/debug/bundle/macos/Munia Dev Relay.app"
codesign --force --sign - "$app"
codesign --verify --strict "$app"
cd ../..
```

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
paste its public Endpoint ID in **Approved devices** and select **Approve device**. Adding a device while the Host runs briefly restarts its listener to
apply the allowlist. Turning the switch off closes the listener and its sessions.
Check for `Relay Dev LAN ready` in `~/Library/Logs/Munia Dev Relay/oratype.log`
when troubleshooting the bind.

## Research IME connection import

The QR code, visible configuration field and clipboard all carry the same UTF-8
JSON object. For example:

```json
{"version":1,"transport":"lan","locator":"192.168.1.20:42179","hostEndpointId":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}
```

- Require integer `version: 1` and `transport: "lan"`.
- Parse `locator` as a private IPv4 address and nonzero UDP port. Construct the
  client node in LAN mode, bound to its own Wi-Fi interface, which may use port
  zero. Build the peer address as
  `EndpointAddr::new(pinned_id).with_ip_addr(locator)` and require the Direct path.
- Parse `hostEndpointId` as the pinned public 64-hex Endpoint ID. The user compares
  or imports this directly from the Mac and keeps the phone’s own identity on
  the phone. Show the phone’s public Endpoint ID separately so the user can
  approve it on the Mac. Importing the QR cannot grant Host admission.
- Send one canonical RIFF/WAVE recording, signed PCM16, mono, 16 kHz, up to 15
  seconds. A successful response contains UTF-8 transcript bytes.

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
approval, local synthetic audio, shutdown, port release, and re-enable with the
same Host pin. It runs independently of the copied PC Speech settings.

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
