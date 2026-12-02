import { isNative, nativeDeviceCode, nativeDeviceToken, type DeviceCodeResponse, type DeviceTokenResponse } from './native'

export const DEVICE_CLIENT_ID_KEY = 'ghm_oauth_client_id'
export const DEVICE_SCOPE = 'repo read:user workflow notifications gist'

export function getDeviceClientId(): string {
  try {
    return localStorage.getItem(DEVICE_CLIENT_ID_KEY) || ''
  } catch {
    return ''
  }
}

export function setDeviceClientId(value: string): void {
  try {
    localStorage.setItem(DEVICE_CLIENT_ID_KEY, value.trim())
  } catch {}
}

export async function requestDeviceCode(clientId: string): Promise<DeviceCodeResponse> {
  if (isNative()) return nativeDeviceCode(clientId, DEVICE_SCOPE)
  const res = await fetch('/api/auth/device/code', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ client_id: clientId, scope: DEVICE_SCOPE }),
  })
  const data = await res.json()
  if (!res.ok || data.error) throw new Error(data.error_description || data.error || `HTTP ${res.status}`)
  return data as DeviceCodeResponse
}

export async function requestDeviceToken(clientId: string, deviceCode: string): Promise<DeviceTokenResponse> {
  if (isNative()) return nativeDeviceToken(clientId, deviceCode)
  const res = await fetch('/api/auth/device/token', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ client_id: clientId, device_code: deviceCode }),
  })
  return (await res.json()) as DeviceTokenResponse
}

export function deviceLoginHelpUrl(): string {
  return 'https://github.com/settings/applications/new'
}
