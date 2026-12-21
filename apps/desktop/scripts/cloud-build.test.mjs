import { expect, it } from 'vitest'
import { cloudBuild } from '../cloud-build'
import staging from '../src-tauri/tauri.staging.conf.json'
import production from '../src-tauri/tauri.production.conf.json'
import windowsProduction from '../src-tauri/tauri.windows-production.conf.json'
import relayDev from '../src-tauri/tauri.relay-dev.conf.json'

it.each([
  [staging, 'cloud-staging', '-staging'],
  [production, 'cloud-production', ''],
  [windowsProduction, 'cloud-production', ''],
])('pairs the hosted frontend and Cargo environments for %s', (overlay, feature, suffix) => {
  const mode = overlay.build.beforeBuildCommand.split('--mode ')[1]
  expect(overlay.build.features).toEqual([feature])
  expect(cloudBuild(mode, { VITE_AGENT_TEST_LOGIN: '1' })).toEqual({
    MUNIA_CLOUD_INTEGRATION: 'true',
    VITE_AGENT_TEST_LOGIN: '',
    VITE_KOEL_API_URL: `https://api${suffix}.koelony.com`,
    VITE_KOEL_RELAY_URL: `https://relay${suffix}.koelony.com`,
    VITE_KOEL_APP_URL: `https://app${suffix}.koelony.com`,
  })
  for (const name of ['VITE_KOEL_API_URL', 'VITE_KOEL_RELAY_URL', 'VITE_KOEL_APP_URL']) {
    for (const url of [
      'https://api-dev.koelony.com',
      'http://localhost:8787',
      'https://other.test',
    ]) {
      expect(() => cloudBuild(mode, { [name]: url })).toThrow(name)
    }
  }
})

it('keeps macOS externalBin out of the Windows production overlay', () => {
  expect(windowsProduction).not.toHaveProperty('bundle.externalBin')
})

it('keeps local Worker overrides and password login exclusive to Relay Dev', () => {
  const mode = relayDev.build.beforeBuildCommand.split('--mode ')[1]
  const env = { VITE_AGENT_TEST_LOGIN: '1', VITE_KOEL_API_URL: 'http://localhost:8787' }
  expect(cloudBuild(mode, env)).toMatchObject({
    ...env,
    MUNIA_CLOUD_INTEGRATION: 'true',
    VITE_KOEL_RELAY_URL: 'https://relay-dev.koelony.com',
  })
  expect(() => cloudBuild(mode, { VITE_KOEL_API_URL: 'http://api-dev.koelony.com' })).toThrow()
  expect(() => cloudBuild(mode, { VITE_KOEL_RELAY_URL: 'http://localhost:8443' })).toThrow()
  expect(cloudBuild('production', env)).toMatchObject({
    MUNIA_CLOUD_INTEGRATION: 'false',
    VITE_AGENT_TEST_LOGIN: '',
    VITE_KOEL_API_URL: '',
  })
})
