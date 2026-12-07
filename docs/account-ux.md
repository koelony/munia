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
