/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_KOEL_API_URL: string
  readonly VITE_KOEL_RELAY_URL: string
  readonly MUNIA_CLOUD_INTEGRATION?: 'true' | 'false'
}
