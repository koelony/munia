# Koelony account

Sign-in is optional. Desktop opens **Account** from the sidebar below **Relay**. Android has an
Account tab in the bottom bar. Desktop Relay and Android Settings → Devices link to Account.

## Account

The development build shows **Account · Koelony Cloud**. The signed-out view offers **Sign in with
Google**, which creates a Koelony Cloud account on first use. On desktop, signed-in labels use the
verified Google display name and email when available. Older Google accounts receive those
details the next time they sign in.

An unregistered device shows an editable name. Desktop uses the computer name as a default
and reuses the name entered during onboarding. Registering proves ownership of the device key.
The **This device** section offers Rename for a registered device, and **Other devices** shows
availability and lets the owner revoke a device. When the network is unavailable, cached entries
remain visible and server actions are disabled. After session expiry, sign in again to manage
devices.

## Onboarding and Relay

Koelony Cloud appears between Languages and Speech in Desktop development onboarding. **Skip for
now** continues local setup. Signed-in users can choose an online host that reports it is ready
for speech, or choose **Continue model setup**. Pairing and a successful connection check are
required before Munia selects the host and skips speech model setup. AI setup still follows.
The Speech step also offers **Your devices through Relay** when an eligible host is available.
Choosing Koelony Cloud goes straight to the shortcut pages, without the speech, AI and web search
steps or the Ask pages.

The desktop Relay card opens Account when sign-in or registration needs attention. Signed-in
devices on the same account can select a ready host without a manual approval prompt. Direct
pairing uses a time-limited link or QR and still requires host approval. You can return to this
device's models from Relay or from **Models run on** in Settings.

## Restart and recovery

The host revalidates the account session and device grants before resuming account connections.
Revocation ends sessions for the revoked device. Other approved devices keep their sessions.
When the account service is unreachable, account Relay fails closed and reconnects after the
service is reachable again. Direct pairing can work independently. When a session expires,
Account asks the user to sign in again.

For build flags, local tests, service status and deployment, see the
[Koel Cloud setup and deployment guide](koel-cloud.md).

## Android

Account is available from the main navigation. Desktop uses a sidebar entry. The Android debug build puts **Account** between **Home** and **Settings** in the bottom navigation. The **Koelony Cloud** entry in **Settings → Devices** opens the **Account · Koelony Cloud** page. You can also pair devices directly without an account.

### Account

The regular signed-out Android tab offers **Sign in with Google**. The first successful
sign-in creates the account. A signed-in account shows this device, other devices, and
**Sign out**.

After sign-in, an unregistered device shows its editable name, platform role (desktop host or Android client), and Register. While proving ownership of the device key, show “Registering…” and disable repeat submissions. Display Registered only after the service confirms. Show an inline error and Retry on failure. Revoke asks the user to confirm the named device and explains that it loses account relay access.

Recent heartbeats supply online status and path. When offline, show the last successful refresh time, label cached entries as such, and disable server actions. On session expiry, return to sign-in. Signing out clears the local session. On Android the API origin, relay URL and optional CA are build settings. A session whose API origin changes requires a fresh sign-in.

### Relay

On Android, the signed-out **Koelony Cloud** card offers **Sign in** and opens Account.
When signed in, it becomes a **Connected** row with the account name. After the session
expires, **Sign in again** leads back to Account and its tab shows an attention dot.
In **Settings → Devices**, use **Scan QR code** or expand **Pair manually** to paste
the full pairing code. The network hint links to Koelony Cloud and the Tailscale guide.

On desktop, the Relay page links to Account and shows a count for pending pairing
requests. Approval is a host action. Android shows pending, denied, expired or approved
status and saves the host locator after approval. The development **Force relay**
switch allows path verification.

### Restart and recovery

The Mac saves each host-approved client key and pairing ID alongside its local Relay settings. On launch it reads its account session from Keychain, checks the registered host and its same-account pairings, and resumes its relay listener. Revoking a device closes the listener’s existing sessions and removes that grant. Other approved phones can reconnect. After an expired session, Settings shows a badge and Account offers **Sign in again**. Signing in with the same account proves possession of the saved host key again.

If the directory is unreachable, Account and Relay warn that cached approvals expire seven days after their last successful check. An expired lease suspends account Relay until the Mac can revalidate. Same Wi-Fi and Tailscale keep their own approvals.

On Android the visible Relay devices card checks the selected account host automatically. During a host restart it shows **Reconnecting…**, then **Connected via Koelony relay** on admission. A pending voice job retries connection for up to two minutes before offering an error. The phone keeps its saved host pin and sends each account-relayed inference request once.

### Android local build

Use the debug variant with `-PisolatedCloudApp=true` for a separate development package with
Cloud integration enabled. The `cloudIntegration` Gradle property controls Account, direct Relay,
host selection and the related Android voice surfaces. Standard debug and release builds
exclude them by default.
The regular Account tab uses Google sign-in for both existing and first-time accounts.
The isolated package keeps the same behavior. Add `-PagentTestLogin=true` to enable
password sign-in and registration in the **Test login (agents)** section.

Set `KOEL_API_URL`, `KOEL_RELAY_URL` and optional `KOEL_RELAY_CA` at build time through
environment variables or Gradle properties. The defaults are `https://api-dev.koelony.com`
and `https://relay-dev.koelony.com`, with WebPKI trust. A custom CA must be a public DER
or PEM X.509 CA certificate. For emulator testing, set `KOEL_API_URL=http://10.0.2.2:8787`
and `KOEL_RELAY_URL=https://10.0.2.2:8443` when the services run on the emulator host.
Gradle properties take precedence over environment variables. Upgrades migrate
same-origin sessions, clear sessions tied to a different or unknown API origin,
and ignore the old saved relay CA.
See the [Android build commands](../apps/android/README.md#koel-cloud-development-builds).

Request pairing under Settings → Devices after registering this device. Once the Mac approves,
enable Force relay for Dictate, Translate and the connection check. Disabling Force relay
restores the previously selected direct pairing. Relay access requires an allowlisted endpoint.
