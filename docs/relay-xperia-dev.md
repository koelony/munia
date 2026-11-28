# Xperia acceptance with Munia Dev Relay

The isolated **Munia Dev Relay.app** uses bundle ID `dev.oratype.mac.relay-dev`, its
own app data directory, and the `Munia Dev Relay` Keychain service. It accepts one
paired Android Endpoint ID over direct LAN QUIC. The Host uses the copied active
OpenAI-compatible PC **Speech** preset, input-language hint and existing Munia speech
provider. The response is the Speech transcript. The copied AI Polish preset remains
available in Settings and is outside the Relay request path.

## Build and open

Run from the local Xperia Dev branch checkout with the sibling KoelRelay checkout at
`2ac02de737c4923cbc05629ab1b30d5b3ada1a51`. The renamed crate preserves wire
compatibility with the Android POC.

```sh
npm ci
npm exec -- tauri build --debug --bundles app --features relay-dev \
  --config src-tauri/tauri.relay-dev.conf.json --no-sign --ci
app="src-tauri/target/debug/bundle/macos/Munia Dev Relay.app"
codesign --force --sign - "$app"
codesign --verify --strict "$app"
```

The config copy reads the installed stable bundle's settings file and accepts the
active PC Speech preset. The script copies app preferences and onboarding state into
the new namespace. It disables auto-launch, auto-update, hands-free recording and
typing stats in Dev. The test bundle skips startup shortcut registration. The PC Speech
server accepted the independent probe without a Keychain credential. Models, history,
dictionaries and other user data live in separate files.

With the test bundle closed, pass the Xperia's full public Endpoint ID and the Mac's
concrete Wi-Fi IP. The command copies the original POC Host identity into the Relay Dev data directory
with owner-only permissions. This preserves the public pin and lets the app read its
own identity without needing access to the checkout in Documents.

```sh
python3 scripts/prepare-relay-dev.py \
  --bind-ip "$mac_wifi_ip" --port 42179 \
  --client-id "$xperia_endpoint_id" --identity .relay-poc/host.key
open "$app"
```

Check for `Relay Dev LAN ready` in
`~/Library/Logs/Munia Dev Relay/oratype.log`. In the Android app, select **LAN**,
enter the Mac's Wi-Fi IP and UDP port, and pin the Host's public Endpoint ID.
Both devices need a Wi-Fi network that allows peer traffic. Record a new sentence
under 15 seconds, for example “The library closes at seven this evening.” Confirm
the Android client reports Direct and shows the spoken text. A completed PC upload
creates a `PC Speech response` event with the Android public ID, size, timing and
transcript length. Host diagnostics omit the speech endpoint, credentials and transcript.

To close the test Host, quit **Munia Dev Relay** from its menu. The bundle shuts down
its LAN endpoint during app exit.

## Acceptance checks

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
