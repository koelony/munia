import { useState } from 'react'
import type { MockRelayHosts } from '../Onboarding/useOnboardingRelay'
import { AnimatePresence } from 'framer-motion'
import { DirtyBar } from '../Settings/shared/DirtyBar'
import { useDirtyConfig } from '../Settings/shared/useDirtyConfig'
import { AboutPane } from '../Settings/AboutPane'

/**
 * About, pinned to the bottom of the sidebar. The UI language picker lives here, so the
 * same Save / Reset bar as Settings appears when it is changed.
 */
export function AboutPage({
  onPreviewOnboarding,
}: { onPreviewOnboarding?: (mockHosts?: MockRelayHosts) => void } = {}) {
  const isDirty = useDirtyConfig()
  const [hostCount, setHostCount] = useState<'live' | '0' | '1' | '2'>('live')
  return (
    <div className="flex h-full w-full flex-col text-text-primary">
      <div className="min-h-0 flex-1 overflow-x-hidden overflow-y-auto px-8 pt-2.5 pb-8">
        {import.meta.env.DEV && onPreviewOnboarding && (
          <div className="mb-3 flex flex-wrap items-center gap-3">
            <label className="flex items-center gap-2 text-[13px] text-text-secondary">
              Relay hosts in preview
              <select
                className="popup"
                value={hostCount}
                onChange={(event) => {
                  const value = event.target.value
                  if (value === 'live' || value === '0' || value === '1' || value === '2') {
                    setHostCount(value)
                  }
                }}
              >
                <option value="live">Live devices</option>
                <option value="0">0 mock hosts</option>
                <option value="1">1 mock host</option>
                <option value="2">2 mock hosts</option>
              </select>
            </label>
            <button
              type="button"
              className="btn-secondary"
              onClick={() =>
                onPreviewOnboarding(
                  hostCount === 'live' ? undefined : (Number(hostCount) as MockRelayHosts),
                )
              }
            >
              Preview Koelony Cloud onboarding
            </button>
          </div>
        )}
        <AboutPane />
      </div>
      <AnimatePresence>{isDirty && <DirtyBar />}</AnimatePresence>
    </div>
  )
}
