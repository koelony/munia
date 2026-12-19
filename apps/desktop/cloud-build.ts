import origins from './cloud-origins.json'

// Vite's default "production" mode is the ordinary, Cloud-off release.
export function cloudBuild(mode: string, env: Record<string, string | undefined>) {
  const dev = mode === 'cloud-integration'
  const hosted = mode === 'staging' || mode === 'cloud-production'
  const defaults = dev ? origins.dev : mode === 'staging' ? origins.staging : origins.production
  const settings: Record<string, string> = {
    MUNIA_CLOUD_INTEGRATION: String(dev || hosted),
    VITE_AGENT_TEST_LOGIN: dev && env.VITE_AGENT_TEST_LOGIN === '1' ? '1' : '',
  }
  for (const [name, origin] of Object.entries(defaults)) {
    const value = env[name]?.trim() || origin
    if (hosted && value !== origin) throw new Error(`${name} does not match ${mode}`)
    if (dev || hosted) {
      const url = new URL(value)
      const local =
        dev && name === 'VITE_KOEL_API_URL' && ['localhost', '127.0.0.1'].includes(url.hostname)
      if (
        !(url.protocol === 'https:' || (local && url.protocol === 'http:')) ||
        url.username ||
        url.password ||
        url.pathname !== '/' ||
        url.search ||
        url.hash
      )
        throw new Error(`Invalid ${name} origin`)
      settings[name] = url.origin
    } else {
      settings[name] = ''
    }
  }
  return settings
}
