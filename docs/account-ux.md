# Koelony account

Settings owns the account on desktop and Android. Sign-in is optional during onboarding. Desktop uses a sidebar entry and Android opens Account from a Settings card. Returning from Account restores the originating screen. The development build exposes Account for device management and Relay today, leaving room for hosted inference and usage later.

## Account

```
Settings / Account           Settings / Account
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
Koelony account             Koelony account
Signed in as demo · Manage        Signed in as demo · Manage
Phone requests pairing            Studio Mac   [Request pairing]
Fingerprint …  [Approve] [Deny]   Waiting for host approval…
```

Both signed-out cards read “Connect from anywhere with a Koelony account” and open Account. On desktop, a pending count on the Relay settings entry leads to the requesting phone and its fingerprint. Approval is a host action. Android shows pending, denied, expired or approved status. Only approval saves the host locator. After a successful relay connection the status reads “Connected via Koelony relay”. The development Force relay switch allows path verification.

## Restart and recovery

The Mac saves each host-approved client key and pairing ID alongside its local Relay settings. On launch it reads its account session from Keychain, checks the registered host and its same-account pairings, and resumes its relay listener. Revoking a device closes the listener’s existing sessions and removes that grant. Other approved phones can reconnect. After an expired session, Settings shows a badge and Account offers **Sign in again**. Signing in with the same account proves possession of the saved host key again.

If the directory is unreachable, Account and Relay warn that cached approvals expire seven days after their last successful check. An expired lease suspends account Relay until the Mac can revalidate. Same Wi-Fi and Tailscale keep their own approvals.

On Android the visible Relay devices card checks the selected account host automatically. During a host restart it shows **Reconnecting…**, then **Connected via Koelony relay** on admission. A pending voice job retries connection for up to two minutes before offering an error. The phone keeps its saved host pin and sends each account-relayed inference request once.

## Android local build

Use the debug variant. Pass `-PisolatedCloudApp` to Gradle to install an independent development package alongside the keyboard. Account and Relay default to `https://api-dev.koelony.com` and `https://relay-dev.koelony.com`. For local emulator testing, use Account → Advanced to save `http://10.0.2.2:8787` and `https://10.0.2.2:8443`. Import the public CA certificate (PEM or DER) if the local relay uses a private CA. Request pairing under Speech setup after registering the phone. Once the Mac approves, enable Force relay for Dictate, Translate and the connection check. Disabling Force relay restores the previously selected direct pairing.

Account supports password registration and Sign in with Google. To keep existing devices and pairings, sign in to your password account first and select **Link Google account**. Relay access requires an allowlisted endpoint.
