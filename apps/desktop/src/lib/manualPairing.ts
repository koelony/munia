export function normalizePairingCode(text: string): string | null {
  const code = text.toUpperCase().replace(/[-\t\n\r ]/g, '')
  return /^[0-9A-HJKMNP-TV-Z]{12}$/.test(code) ? code.match(/.{4}/g)!.join('-') : null
}

export function parsePairingAddress(text: string) {
  const match = /^(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5})(?:\?code=(.+))?)?$/.exec(text.trim())
  if (!match) return null
  const [, ip, port, rawCode] = match
  if (ip.split('.').some((octet) => Number(octet) > 255)) return null
  if (port && (+port < 1 || +port > 65535)) return null
  const code = rawCode && normalizePairingCode(rawCode)
  if (rawCode && !code) return null
  return { ip, port, code }
}
