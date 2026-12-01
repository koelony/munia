# Munia relay ASR POC

Run this from the isolated Munia checkout on Apple Silicon. The `relay_poc` example loads
Munia's built-in Whisper engine with Metal and its normal voice and hallucination checks.
The process takes a model path, uses automatic language detection, and has no connection
to Munia's desktop app, preferences, Keychain, or cloud providers.

## Build and prepare identities

The checkout needs the sibling `../koel-relay` at
`2ac02de737c4923cbc05629ab1b30d5b3ada1a51` with a clean working tree. Use a Rust
toolchain compatible with both repositories.

```sh
test "$(git -C ../koel-relay rev-parse HEAD)" = 2ac02de737c4923cbc05629ab1b30d5b3ada1a51
test -z "$(git -C ../koel-relay status --porcelain)"
cargo build --locked --manifest-path apps/desktop/src-tauri/Cargo.toml --features relay-poc --example relay_poc
cargo test --locked --manifest-path apps/desktop/src-tauri/Cargo.toml --features relay-poc --example relay_poc
```

Use an existing verified Munia Whisper model file or download the checked model into the isolated
checkout. Keep identities and any test recordings out of Git.

```sh
mkdir -p -m 700 .relay-poc
git check-ignore -q .relay-poc/ || printf '\n/.relay-poc/\n' >> "$(git rev-parse --git-path info/exclude)"

model=.relay-poc/ggml-large-v3-turbo-q5_0.bin
if [ ! -f "$model" ]; then
  curl -fLSs --retry 2 \
    'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin?download=true' \
    -o "$model.part" &&
  printf '%s  %s\n' 394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2 "$model.part" |
    shasum -a 256 -c - &&
  mv "$model.part" "$model"
fi

# Path to the CLI already built from the pinned KoelRelay checkout.
key_cli=../koel-relay/target/debug/koel-relay
if [ ! -x "$key_cli" ]; then
  cargo build --locked --manifest-path ../koel-relay/Cargo.toml \
    --target-dir .relay-poc/koel-relay-target --bin koel-relay
  key_cli=.relay-poc/koel-relay-target/debug/koel-relay
fi
host_id=$("$key_cli" id .relay-poc/host.key)
lan_client_id=$("$key_cli" id .relay-poc/lan-client.key)
```

Each device keeps its own private 32-byte key in an owner-only file and shares only
the public Endpoint ID. Reusing the key makes the stable Endpoint ID survive a restart.

## Strict LAN smoke test

In two terminals, set `poc=apps/desktop/src-tauri/target/debug/examples/relay_poc`. Set `host_ip`
and `client_ip` to the interfaces on the LAN taking part in the test (they can be the
same IP when using two processes on one Mac). Run the commands from the isolated checkout.

```sh
"$poc" host --identity .relay-poc/host.key --model "$model" \
  --allow "$lan_client_id" --lan "$host_ip:42179"
```

After the Host prints `ready`, send the existing human-spoken Cantonese fixture
(Common Voice, CC0) and check that the client reports `path=Direct`. The reference
is 「我外婆住喺西營盤星鑽」. Whisper can render spoken Cantonese as written Chinese.

```sh
"$poc" request --identity .relay-poc/lan-client.key --host "$host_id" \
  --lan "$client_ip:0" --direct "$host_ip:42179" \
  --wav evals/speech/yue/audio/common-voice/sp-yue-cv-001.wav
```

## Private HTTPS relay

Stop the LAN Host before starting the relay Host with the same identity. Set `relay_url`
to the owner-provided private HTTPS relay, and `android_id` and `pc_id` to the clients'
approved public IDs. The relay owner must also admit the Host and client IDs at the relay.

```sh
"$poc" host --identity .relay-poc/host.key --model "$model" \
  --allow "$android_id" --allow "$pc_id" --relay "$relay_url"
```

On the client, use the paired key and the same URL in explicit RelayOnly mode. If using
this example as the client, run `"$poc" request --identity "$client_key" --host "$host_id"
--relay "$relay_url" --wav "$clip"`. The client checks that iroh selected `Relay`. For
independent mobile and PC tests, speak a fresh short sentence, such as “The violet
umbrella is beside the library door.” Compare the transcript to what the tester actually
said. Exercise Host admission by connecting from an ID allowed at the relay but omitted
from the Host. Expect `Unauthorized` during connection.

Both modes send one whole RIFF/WAVE request (44-byte canonical header, signed little-endian
PCM16 mono, 16 kHz, 1 sample to 15 seconds) and return UTF-8 transcript bytes. Extra chunks,
mismatched lengths and oversized clips are rejected. Silence can return an empty transcript.
KoelRelay bounds the handler at 25 seconds and the client request at 30 seconds. The Host
loads the model before listening and admits one inference at a time. The built-in engine
releases the model after 10 minutes of inactivity and reloads it on the next spoken clip.

To canonicalize a short test recording with FFmpeg:

```sh
ffmpeg -i input.wav -map_metadata -1 -ac 1 -ar 16000 -c:a pcm_s16le -fflags +bitexact .relay-poc/test.wav
```

### Android DNS

Initialize iroh's system DNS on Android before calling `Node::bind`. From the client's
JNI setup, call `iroh::dns::install_android_jni_context` once with the process JavaVM
and a global reference to the Android Application Context. Keep both alive for the
process lifetime. This lets iroh resolve a private MagicDNS hostname the same way as
the app's Android networking stack. KoelRelay uses iroh's embedded WebPKI roots to
validate the HTTPS certificate.

## Results on Apple M1 Pro

The Host used the checked `ggml-large-v3-turbo-q5_0.bin` model via Metal. Request
times include the WAV upload and UTF-8 result, measured after session admission.

| Client | Path | Request | Result |
| --- | --- | ---: | --- |
| Two local Mac processes on the LAN IP | Direct | 1,163 ms | Human Cantonese Common Voice sample. Whisper returned 「外婆住在西營盤星鑽」. |
| Two local Mac processes on the LAN IP | Direct | 2,294 ms | English benchmark fixture. Whisper returned “Can we move the meeting to 4 p.m. tomorrow? I'll send the agenda tonight.” |
| Windows PC | Relay | 1,717 ms | Independent synthetic speech. “mailbox” was misheard as “male docks”. |
| Windows PC | Relay | 1,149 ms | Second synthetic utterance. Whisper returned “7 green apples are on the kitchen table.” |
| Android emulator on separate Mac | Relay | 1,804 ms | Android Rust client sent a prerecorded synthetic fixture. Whisper returned “The purple bicycle is beside the library.” exactly. |

The Windows negative identity was admitted by the relay and rejected by the Host
with `Unauthorized`. The initial Android Rust connection timed out before Host
admission. It passed after the JNI DNS setup above. The emulator booted with
`-no-audio` and its AudioRecord probe contained no intelligible speech, so live
capture and cellular transport remain unverified.

## Cleanup

Press Ctrl+C or send SIGTERM to the exact Host process. Wait for the process to close its iroh
endpoint and unload the Metal model. Ask the private relay owner to stop the temporary relay
after the clients finish. Remove only the test audio or logs you created. Keep the Host key if
the same Endpoint ID will be used again.
