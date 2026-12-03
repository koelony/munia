# Koelony account

Sign-in is optional. Desktop opens Account from the sidebar below Relay. Android opens Account beside Speech setup at the top level of Settings. Both Relay screens link directly to Account. Android’s back bar returns to the originating screen. The development build exposes Account for device management and Relay today, leaving room for hosted inference and usage later.

## Account

```
Account                     Account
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
Relay                             Speech setup / Relay devices
Koel Cloud                  Koel Cloud
Connected · Manage account        Connected · Manage account
Phone requests pairing            Studio Mac   [Request pairing]
Fingerprint …  [Approve] [Deny]   Waiting for host approval…
Same Wi-Fi                        Same Wi-Fi
Tailscale  [toggle]                Tailscale
```

Both signed-out cards offer Koel Cloud for seamless relay and open Account. On desktop, a pending count on the Relay sidebar entry leads to the requesting phone and its fingerprint. Approval is a host action. Android shows pending, denied, expired or approved status. Only approval saves the host locator. After a successful relay connection the status reads “Connected via Koelony relay”. The development Force relay switch allows path verification.

## Restart and recovery

The Mac saves each host-approved client key and pairing ID alongside its local Relay settings. On launch it reads its account session from Keychain, checks the registered host and its same-account pairings, and resumes its relay listener. Revoking a device closes the listener’s existing sessions and removes that grant. Other approved phones can reconnect. After an expired session, the Account sidebar entry shows a warning and the page offers **Sign in again**. Signing in with the same account proves possession of the saved host key again.

If the directory is unreachable, Account and Relay warn that cached approvals expire seven days after their last successful check. An expired lease suspends account Relay until the Mac can revalidate. Same Wi-Fi and Tailscale keep their own approvals.

On Android the visible Relay devices card checks the selected account host automatically. During a host restart it shows **Reconnecting…**, then **Connected via Koelony relay** on admission. A pending voice job retries connection for up to two minutes before offering an error. The phone keeps its saved host pin and sends each account-relayed inference request once.

## Desktop local build

Use the debug Tauri build with the relay-dev feature and the dedicated Relay development app identifier. Account and Relay default to `https://api-dev.koelony.com` and `https://relay-dev.koelony.com`. To use local services, set their URLs in Advanced. For a relay using a private CA, place its public CA certificate, in DER format, in the development app data directory as `relay-ca.der`. Start the LAN host with the intended development Speech and AI presets first. The relay-only listener uses the same host identity and the approved account pairings saved in the dev app’s relay-host.json.

For an emulator walkthrough, create a private directory with a unique name and set MUNIA_TEST_HOST_DIR to it. Set MUNIA_TEST_USER, MUNIA_TEST_PASSWORD, MUNIA_TEST_CA_DER and MUNIA_TEST_STUB_ADDR. The stub must listen on loopback and serve both OpenAI-compatible endpoints. Start the local Worker on port 8787 and TLS relay on port 8443. From the desktop Tauri crate, run `cargo test --features relay-dev --lib interactive_cloud_host -- --ignored --nocapture`. Compare the pending client to the phone and write the chosen request ID to `approve` inside the fixture directory. Create an empty `stop` file to shut down the host cleanly. Rerun the same binary and directory to verify recovery using the stored Keychain credential. The password is only needed for initial enrollment. At cleanup, run the fixture with MUNIA_TEST_REMOVE_SESSION set to delete its temporary Keychain entry, then remove the private directory.

Account supports password registration and Sign in with Google. To keep existing devices and pairings, sign in to your password account first and select **Link Google account**. Relay access requires an allowlisted endpoint.

The ignored Rust test `live_google_session` exercises the desktop authorization, loopback callback, Worker exchange, session check and sign-out. Set `MUNIA_TEST_BROWSER` to an executable accepting the authorization URL. For the dev walkthrough, the launcher opened that URL in toolbox Chromium and forwarded the redirect port from container loopback to the same port on `host.docker.internal`. Two interactive sign-ins returned the same Koel Cloud account.
