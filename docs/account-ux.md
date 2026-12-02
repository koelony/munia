# Koelony account (dev)

Settings owns the account on desktop and Android. Sign-in is optional during onboarding. Desktop uses a sidebar entry and Android opens Account from a Settings card. Returning from Account restores the originating screen. The development build exposes Account for device management and Relay today, leaving room for hosted inference and usage later.

## Account

```
Settings / Account (dev)           Settings / Account (dev)
Sign in to Koelony                 Signed in as demo
Username  [             ]          This device
Password  [             ]            Studio Mac · Host · Registered
[Sign in]                          My devices
▸ Advanced                           Phone · Client · Last seen 2h ago
                                     Last path: Same Wi-Fi   [Revoke]
                                   ▸ Advanced            [Sign out]
```

After sign-in, an unregistered device shows its editable name, platform role (desktop host or Android client), and Register. While proving ownership of the device key, show “Registering…” and disable repeat submissions. Display Registered only after the service confirms. Show an inline error and Retry on failure. Revoke asks the user to confirm the named device and explains that it loses account relay access.

Recent heartbeats supply online status and path. When offline, show the last successful refresh time, label cached entries as such, and disable server actions. On session expiry, return to sign-in. Signing out clears the local session. Advanced contains the API and relay URLs. Changing API origin requires a fresh sign-in.

## Relay

```
Settings / Relay                  Speech setup / Relay devices
Same Wi-Fi                        Same Wi-Fi
Tailscale  [toggle]               Tailscale  [existing hints]
Koelony account (dev)             Koelony account (dev)
Signed in as demo · Manage        Signed in as demo · Manage
Phone requests pairing            Studio Mac   [Request pairing]
Fingerprint …  [Approve] [Deny]   Waiting for host approval…
```

Both signed-out cards read “Connect from anywhere with a Koelony account” and open Account. On desktop, a pending count on the Relay settings entry leads to the requesting phone and its fingerprint. Approval is a host action. Android shows pending, denied, expired or approved status. Only approval saves the host locator. After a successful relay connection the status reads “Connected via Koelony relay”. The development Force relay switch allows path verification.

## Desktop local build

Use the debug Tauri build with the relay-dev feature and the dedicated Relay development app identifier. The local HTTPS relay defaults to port 8443. Place the public development CA, in DER format, in the development app data directory as `relay-ca.der`. Start the LAN host with the intended development Speech and AI presets first. Each approval starts or refreshes a separate relay-only host with the same identity. The local relay approval set is scoped to that running host. Its five-second directory check shuts down the relay router if membership is revoked or the service becomes unavailable. Approve a new request to reopen it.

For an emulator walkthrough, the ignored Rust library test `interactive_cloud_host` starts the desktop host with disposable identity and in-memory Speech and AI presets. Set `MUNIA_TEST_USER`, `MUNIA_TEST_PASSWORD`, `MUNIA_TEST_CA_DER`, `MUNIA_TEST_STUB_ADDR` (a loopback HTTP socket serving both OpenAI-compatible endpoints) and `MUNIA_TEST_APPROVAL_FILE` (a new file path in a private test directory). Start the account Worker on port 8787 and TLS relay on port 8443. Run `cargo test --features relay-dev --lib interactive_cloud_host -- --ignored --nocapture` from the desktop Tauri crate. Compare the pending client with the test phone, then write the chosen request ID to the approval file. The fixture closes its relay host and exits when the account revokes the client.
