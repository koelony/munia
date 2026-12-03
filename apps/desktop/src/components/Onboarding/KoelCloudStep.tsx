import { useId } from 'react'
import { Group, Row } from '../ui/Group'
import { GoogleSignInButton } from '../ui/GoogleSignInButton'
import { isDeviceOnline, type OnboardingRelay } from './useOnboardingRelay'

export function KoelCloudStep({
  relay,
  onContinue,
}: {
  relay: OnboardingRelay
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
          <div className="cloud-card px-4 py-3">
            <label htmlFor={nameId} className="block text-[13px] font-medium">
              This device’s name
            </label>
            <input
              id={nameId}
              className="field mt-2 w-full"
              value={relay.name}
              maxLength={80}
              disabled={relay.busy}
              onChange={(event) => relay.setName(event.target.value)}
            />
            {!relay.validName && (
              <p className="mt-1 text-[12px] text-error">Enter a shorter device name.</p>
            )}
          </div>
          {relay.loading && <p role="status">Looking for your devices…</p>}
          {relay.rows.length > 0 && (
            <Group label="Other devices" flush>
              {relay.rows.map((device) => (
                <Row
                  key={device.endpoint}
                  label={device.name}
                  help={isDeviceOnline(device) ? 'Online' : 'Offline'}
                />
              ))}
            </Group>
          )}
          {relay.error && (
            <p className="text-error" role="alert">
              {relay.error}
            </p>
          )}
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
      <div className="text-center">
        <button
          type="button"
          className="btn-secondary px-4 py-1.5 text-[13px]"
          onClick={onContinue}
        >
          {relay.signedIn ? 'Continue model setup' : 'Skip for now'}
        </button>
      </div>
    </div>
  )
}
