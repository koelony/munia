# Koelony account

Sign-in is optional. Desktop opens **Account** from the sidebar below **Relay**. Android has an
Account tab in the bottom bar. Desktop Relay and Android Settings → Devices link to Account.

## Account

The development build shows **Account · Koel Cloud**. The signed-out view offers **Sign in with
Google**, which creates a Koel Cloud account on first use. On desktop, signed-in labels use the
verified Google display name and email when available. Older Google accounts receive those
details the next time they sign in.

An unregistered device shows an editable name. Desktop uses the computer name as a default
and reuses the name entered during onboarding. Registering proves ownership of the device key.
The **This device** section offers Rename for a registered device, and **Other devices** shows
availability and lets the owner revoke a device. When the network is unavailable, cached entries
remain visible and server actions are disabled. After session expiry, sign in again to manage
devices.

## Onboarding and Relay

Koel Cloud appears between Languages and Speech in Desktop development onboarding. **Skip for
now** continues local setup. Signed-in users can choose an online host that reports it is ready
for speech, or choose **Continue model setup**. Pairing and a successful connection check are
required before Munia selects the host and skips speech model setup. AI setup still follows.
The Speech step also offers **Your devices through Relay** when an eligible host is available.

The desktop Relay row reads **Koel Cloud · Sign in** or **Connected · <account>** and opens
Account. The Relay sidebar badge points to pending pairing requests. Approval happens on the
host. Android shows pending, denied, expired and approved requests. After a successful relay
connection the status reads **Connected via Koelony relay**. The development Force relay switch
allows path verification.

## Restart and recovery

The Mac saves each host-approved client key and pairing ID alongside its local Relay settings. On launch it reads its account session from Keychain, checks the registered host and its same-account pairings, and resumes its relay listener. Revoking a device closes the listener’s existing sessions and removes that grant. Other approved phones can reconnect. After an expired session, the Account sidebar entry shows a warning and the page offers **Sign in again**. Signing in with the same account proves possession of the saved host key again.

If the directory is unreachable, Account and Relay warn that cached approvals expire seven days after their last successful check. An expired lease suspends account Relay until the Mac can revalidate. Same Wi-Fi and Tailscale keep their own approvals.

On Android the visible Relay devices card checks the selected account host automatically. During a host restart it shows **Reconnecting…**, then **Connected via Koelony relay** on admission. A pending voice job retries connection for up to two minutes before offering an error. The phone keeps its saved host pin and sends each account-relayed inference request once.

## Desktop local build

Use a debug Tauri build with the `relay-dev` feature and the dedicated Relay development bundle
ID. An isolated profile can append a nonempty suffix to `dev.oratype.mac.relay-dev`.

Set the URLs before starting Vite or building the app. Account ignores saved URL overrides from
older builds.

| Environment variable | Default |
| --- | --- |
| `VITE_KOEL_API_URL` | `https://api-dev.koelony.com` |
| `VITE_KOEL_RELAY_URL` | `https://relay-dev.koelony.com` |
| `VITE_AGENT_TEST_LOGIN` | Unset. Set to `1` to expose password sign-in and registration under **Test login (agents)**. |

For a local Worker, set `VITE_KOEL_API_URL=http://127.0.0.1:8787` and use the agent test login
with a disposable account. Google sign-in uses the hosted dev API. Vite reads both configured
URLs. The Rust relay URL fallback also reads `VITE_KOEL_RELAY_URL` when building from a shell
with that variable exported.

For a relay using a private CA, place its public DER certificate in the development app data
directory as `relay-ca.der`. Start the LAN host with the intended development Speech and AI
presets. The relay-only listener reuses the host identity and approved account pairings from
`relay-host.json`.

In Vite development mode, **About → Relay hosts in preview** selects live devices or zero, one
or two mock hosts. Choose **Preview Koel Cloud onboarding** to open the step. Mock hosts skip
the connection calls and leave the actual Relay speech preset alone.

For an emulator walkthrough, create a private directory with a unique name and set MUNIA_TEST_HOST_DIR to it. Set MUNIA_TEST_USER, MUNIA_TEST_PASSWORD, MUNIA_TEST_CA_DER and MUNIA_TEST_STUB_ADDR. The stub must listen on loopback and serve both OpenAI-compatible endpoints. Start the local Worker on port 8787 and TLS relay on port 8443. From the desktop Tauri crate, run `cargo test --features relay-dev --lib interactive_cloud_host -- --ignored --nocapture`. Compare the pending client to the phone and write the chosen request ID to `approve` inside the fixture directory. Create an empty `stop` file to shut down the host cleanly. Rerun the same binary and directory to verify recovery using the stored Keychain credential. The password is only needed for initial enrollment. At cleanup, run the fixture with MUNIA_TEST_REMOVE_SESSION set to delete its temporary Keychain entry, then remove the private directory.

In an agent-test build, a password account can keep its existing devices and pairings by signing in first and selecting **Link Google account**. Relay access requires an allowlisted endpoint.

The ignored Rust test `live_google_session` exercises the desktop authorization, loopback callback, Worker exchange, session check and sign-out. Set `MUNIA_TEST_BROWSER` to an executable accepting the authorization URL. For the dev walkthrough, the launcher opened that URL in toolbox Chromium and forwarded the redirect port from container loopback to the same port on `host.docker.internal`. Two interactive sign-ins returned the same Koel Cloud account.
