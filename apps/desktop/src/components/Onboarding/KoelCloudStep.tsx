import { useId, useState } from 'react'
import { Group, Row } from '../ui/Group'
import { GoogleSignInButton } from '../ui/GoogleSignInButton'
import { isDeviceOnline, type OnboardingRelay, type RelayHostChoice } from './useOnboardingRelay'

export function RelayHostPicker({
  relay,
  selected,
  applying,
  actionLabel,
  offerSelected = false,
  onUseSpeech,
}: {
  relay: OnboardingRelay
  selected: RelayHostChoice | null
  applying: boolean
  actionLabel: string
  offerSelected?: boolean
  onUseSpeech: (device: RelayHostChoice, mock: boolean) => Promise<void>
}) {
  const groupId = useId()
  const [selection, setSelection] = useState<string | null>(null)
  const chosen =
    relay.hosts.find((device) => device.endpoint === (selection ?? selected?.endpoint)) ??
    (relay.hosts.length === 1 ? relay.hosts[0] : undefined)
  const busy = relay.busy || applying
  const unavailable = relay.rows.filter(
    (device) => !relay.hosts.some((host) => host.endpoint === device.endpoint),
  )
  return (
    <div className="space-y-3">
      {relay.loading ? (
        <p className="text-[12px] text-text-secondary" role="status">
          Looking for your devices…
        </p>
      ) : (
        <>
          {relay.hosts.length > 0 ? (
            <fieldset className="min-w-0 space-y-2" disabled={busy}>
              <legend className="group-label mx-0">Use another device for speech</legend>
              {relay.hosts.map((device) => (
                <label
                  key={device.endpoint}
                  className="cloud-card relay-host-option flex cursor-pointer items-center gap-3 px-3.5 py-2.5"
                >
                  <input
                    type="radio"
                    className="accent-text-primary"
                    name={groupId}
                    checked={chosen?.endpoint === device.endpoint}
                    onChange={() => setSelection(device.endpoint)}
                  />
                  <span className="min-w-0">
                    <span className="block break-words text-[13px] font-medium">{device.name}</span>
                    <span className="block text-[12px] text-success">
                      Online · Ready for speech
                    </span>
                  </span>
                </label>
              ))}
            </fieldset>
          ) : (
            <p className="cloud-card px-4 py-3 text-[13px] text-text-secondary">
              No other devices ready yet. You can connect them later in Relay.
            </p>
          )}
          {unavailable.length > 0 && (
            <Group label="Other devices" flush>
              {unavailable.map((device) => (
                <Row
                  key={device.endpoint}
                  label={device.name}
                  help={
                    device.revoked
                      ? 'Revoked'
                      : !isDeviceOnline(device)
                        ? 'Offline'
                        : device.role !== 'host'
                          ? 'No speech model set up'
                          : 'Speech host unavailable'
                  }
                />
              ))}
            </Group>
          )}
        </>
      )}
      {selected && (
        <p className="text-[13px] text-success" role="status">
          Using {selected.name} — model setup skipped
        </p>
      )}
      {chosen && (offerSelected || chosen.endpoint !== selected?.endpoint) && (
        <button
          type="button"
          className="btn-accent"
          disabled={busy || relay.loading || !relay.validName}
          onClick={() => relay.useHost(chosen, onUseSpeech)}
        >
          {actionLabel}
        </button>
      )}
      {relay.notice && (
        <p className="text-[12px] text-text-secondary" role="status">
          {relay.notice}
        </p>
      )}
      {relay.error && (
        <p className="text-[12px] text-error" role="alert">
          {relay.error}
        </p>
      )}
    </div>
  )
}

export function KoelCloudStep({
  relay,
  selected,
  applying,
  skipError,
  onUseSpeech,
  onContinue,
}: {
  relay: OnboardingRelay
  selected: RelayHostChoice | null
  applying: boolean
  skipError: string
  onUseSpeech: (device: RelayHostChoice, mock: boolean) => Promise<void>
  onContinue: () => void
}) {
  const nameId = useId()
  return (
    <div className="space-y-4">
      {relay.signedIn ? (
        <>
          {relay.label && (
            <p className="text-center text-[13px] text-text-secondary">
              Signed in as <bdi>{relay.label}</bdi>
            </p>
          )}
          {!relay.registered && (
            <div className="cloud-card px-4 py-3">
              <label htmlFor={nameId} className="block text-[13px] font-medium">
                This device’s name
              </label>
              <input
                id={nameId}
                className="field mt-2 w-full"
                value={relay.name}
                maxLength={80}
                disabled={relay.busy || applying}
                onChange={(event) => relay.setName(event.target.value)}
              />
              {!relay.validName && (
                <p className="mt-1 text-[12px] text-error">Enter a shorter device name.</p>
              )}
            </div>
          )}
          {!relay.registered && !relay.mock && relay.hosts.length === 0 && (
            <button
              type="button"
              className="btn-secondary"
              disabled={relay.busy || !relay.validName}
              onClick={relay.register}
            >
              Register this device
            </button>
          )}
          <RelayHostPicker
            relay={relay}
            selected={selected}
            applying={applying}
            actionLabel="Use for speech · Skip speech model setup"
            offerSelected
            onUseSpeech={onUseSpeech}
          />
          {relay.error && relay.rows.length === 0 && !relay.loading && (
            <button type="button" className="btn-secondary" onClick={relay.refresh}>
              Refresh devices
            </button>
          )}
        </>
      ) : (
        <>
          <fieldset
            disabled={relay.busy}
            className="cloud-card flex min-w-0 flex-col items-center gap-4 px-5 py-6 text-center"
          >
            <p className="text-[15px] text-text-secondary">Connect your devices from anywhere</p>
            <GoogleSignInButton onClick={relay.signIn} />
          </fieldset>
          {relay.notice && (
            <p className="text-center text-[12px] text-text-secondary" role="status">
              {relay.notice}
            </p>
          )}
          {(relay.error || relay.expired) && (
            <p className="text-center text-[12px] text-error" role="alert">
              {relay.error || 'Your session ended. Sign in again to see your devices.'}
            </p>
          )}
        </>
      )}
      {skipError && (
        <p className="text-[12px] text-error" role="alert">
          {skipError}
        </p>
      )}
      <div className="text-center">
        <button
          type="button"
          className="btn-secondary px-4 py-1.5 text-[13px]"
          disabled={applying}
          onClick={onContinue}
        >
          {relay.signedIn ? 'Continue model setup' : 'Skip for now'}
        </button>
      </div>
    </div>
  )
}
