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
