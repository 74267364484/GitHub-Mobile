import { isNative, nativeDeviceCode, nativeDeviceToken, type DeviceCodeResponse, type DeviceTokenResponse } from './native'

export const DEVICE_CLIENT_ID_KEY = 'ghm_oauth_client_id'
export const DEVICE_SCOPE = 'repo read:user workflow notifications gist'

/**
 * Built-in OAuth App Client ID. Public information, safe to ship in the client:
 * it only identifies the app in the Device Flow, it is not a secret, and the
 * user still authorizes on github.com/login/device with their own account.
 */
export const DEFAULT_DEVICE_CLIENT_ID = 'Ov23li1cdogxP75sk8n6'

export function getDeviceClientId(): string {
  try {
    return localStorage.getItem(DEVICE_CLIENT_ID_KEY) || DEFAULT_DEVICE_CLIENT_ID
  } catch {
    return DEFAULT_DEVICE_CLIENT_ID
  }
}

export function setDeviceClientId(value: string): void {
  try {
    localStorage.setItem(DEVICE_CLIENT_ID_KEY, value.trim())
  } catch {}
}

/** Turns raw OAuth error codes into something readable on the login page. */
export function deviceErrorMessage(raw: string): string {
  if (raw.includes('device_flow_disabled')) {
    return '这个 Client ID 的 OAuth App 没有勾选 Enable Device Flow，请到 GitHub 应用设置里勾选后重试。'
  }
  if (raw.includes('incorrect_client_credentials')) {
    return 'Client ID 无效，请检查是否复制完整（例如 Ov23li… 或 Iv1.…）。'
  }
  if (raw.includes('unsupported_grant_type')) {
    return '该 OAuth App 不支持 Device Flow，请确认已勾选 Enable Device Flow。'
  }
  return raw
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
