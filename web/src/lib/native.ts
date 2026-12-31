import type { GHConfig } from '../types'

export interface NativeBridge {
  getConfig(): string
  setToken(token: string): string
  clearToken(): string
  setHost(json: string): string
  request(id: string, method: string, path: string, body: string): void
  requestWithToken?(id: string, method: string, path: string, body: string, token: string): void
  graphql(id: string, body: string): void
  testHosts(id: string): void
  fetchImage(id: string, url: string): void
  fetchText(id: string, url: string): void
  openExternal(url: string): void
  openWebSheet?(url: string): void
  openLinkSettings?(): void
  markReady?(): void
  startDownload?(id: string, url: string, filename: string, accept: string, fallback?: string): void
  cancelDownload?(id: string): void
  requestDownloadState?(): void
  getDownloadDir?(): string
  chooseDownloadDir?(id: string): void
  setTheme?(theme: string): void
  getFeatures?(): string
  setFeature?(key: string, enabled: boolean): string
  setAccelSegments?(value: number): string
  setDownloadMirror?(prefix: string): string
  setDownloadMirrorAuto?(enabled: boolean): string
  setMirrorSource?(id: string): string
  requestOverlayPermission?(): void
  requestIgnoreBatteryOptimizations?(): void
  deviceCode?(id: string, clientId: string, scope: string): void
  deviceToken?(id: string, clientId: string, deviceCode: string): void
}

declare global {
  interface Window {
    OctoDeck?: NativeBridge
    __octoDeckResolve?: (id: string, payload: string, error: string) => void
    __octoDownloadProgress?: (id: string, payload: string) => void
    __octoOpenUrl?: (url: string) => void
    __octoOpenUrls?: (urls: string[]) => void
    __octoFeaturesChanged?: () => void
  }
}

type Pending = {
  resolve: (value: any) => void
  reject: (reason: Error) => void
  timer: number
}

const pending = new Map<string, Pending>()
let seq = 0

export function isNative(): boolean {
  return typeof window !== 'undefined' && Boolean(window.OctoDeck)
}

export function initNativeBridge(): void {
  if (!isNative()) return
  window.__octoDeckResolve = (id: string, payload: string, error: string) => {
    const p = pending.get(id)
    if (!p) return
    pending.delete(id)
    window.clearTimeout(p.timer)
    if (error) {
      p.reject(new Error(error))
      return
    }
    try {
      p.resolve(JSON.parse(payload))
    } catch (e) {
      p.reject(e instanceof Error ? e : new Error(String(e)))
    }
  }
  window.__octoDownloadProgress = (id: string, payload: string) => {
    let detail: Record<string, unknown> = {}
    try {
      detail = JSON.parse(payload)
    } catch {}
    window.dispatchEvent(new CustomEvent('octo-download', { detail: { id, ...detail } }))
  }
  window.__octoOpenUrl = (url: string) => {
    window.dispatchEvent(new CustomEvent('octo-open-url', { detail: url }))
  }
  window.__octoOpenUrls = (urls: string[]) => {
    window.dispatchEvent(new CustomEvent('octo-open-urls', { detail: urls }))
  }
  window.__octoFeaturesChanged = () => {
    window.dispatchEvent(new CustomEvent('octo-features-changed'))
  }
  window.OctoDeck?.markReady?.()
}

function callAsync<T>(invoke: (id: string) => void, timeoutMs = 45000): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    if (!isNative()) {
      reject(new Error('Native bridge unavailable'))
      return
    }
    const id = `r${Date.now().toString(36)}${(seq++).toString(36)}`
    const timer = window.setTimeout(() => {
      pending.delete(id)
      reject(new Error('原生桥接超时'))
    }, timeoutMs)
    pending.set(id, { resolve, reject, timer })
    try {
      invoke(id)
    } catch (e) {
      pending.delete(id)
      window.clearTimeout(timer)
      reject(e instanceof Error ? e : new Error(String(e)))
    }
  })
}

export function nativeConfig(): GHConfig | null {
  if (!isNative()) return null
  try {
    return JSON.parse(window.OctoDeck!.getConfig()) as GHConfig
  } catch {
    return null
  }
}

export function nativeSetToken(token: string): void {
  window.OctoDeck?.setToken(token)
}

export function nativeClearToken(): void {
  window.OctoDeck?.clearToken()
}

export function nativeSetHost(json: string): string {
  return window.OctoDeck?.setHost(json) || ''
}

export function nativeRequest<T>(method: string, path: string, body?: unknown): Promise<T> {
  const payload = body == null ? '' : JSON.stringify(body)
  return callAsync<T>((id) => window.OctoDeck!.request(id, method, path, payload))
}

/** Same as [nativeRequest] but uses a candidate token that is not stored yet. */
export function nativeRequestWithToken<T>(method: string, path: string, token: string, body?: unknown): Promise<T> {
  const payload = body == null ? '' : JSON.stringify(body)
  const bridge = window.OctoDeck
  if (!bridge?.requestWithToken) return nativeRequest<T>(method, path, body)
  return callAsync<T>((id) => bridge.requestWithToken!(id, method, path, payload, token))
}

export function nativeCancelDownload(id: string): void {
  window.OctoDeck?.cancelDownload?.(id)
}

/** Asks the engine to replay the state of every known transfer. */
export function nativeRequestDownloadState(): void {
  window.OctoDeck?.requestDownloadState?.()
}

export function nativeGraphql<T>(body: unknown): Promise<T> {
  return callAsync<T>((id) => window.OctoDeck!.graphql(id, JSON.stringify(body)))
}

export function nativeTestHosts<T>(): Promise<T> {
  return callAsync<T>((id) => window.OctoDeck!.testHosts(id))
}

export function nativeFetchImage(url: string): Promise<string> {
  return callAsync<{ dataUrl?: string }>((id) => window.OctoDeck!.fetchImage(id, url), 30000).then((p) => p?.dataUrl || '')
}

export function nativeFetchText(url: string): Promise<{ status: number; text: string }> {
  return callAsync<{ status?: number; text?: string }>((id) => window.OctoDeck!.fetchText(id, url), 30000)
    .then((p) => ({ status: p?.status ?? 200, text: p?.text ?? '' }))
}

export function nativeSetTheme(theme: string): void {
  window.OctoDeck?.setTheme?.(theme)
}

export function nativeOpenExternal(url: string): void {
  window.OctoDeck?.openExternal(url)
}

export interface DownloadDirInfo {
  configured: boolean
  uri: string
  label: string
}

export function nativeDownloadDir(): DownloadDirInfo | null {
  if (!isNative()) return null
  try {
    return JSON.parse(window.OctoDeck!.getDownloadDir?.() || 'null') as DownloadDirInfo
  } catch {
    return null
  }
}

export function nativeChooseDownloadDir(): Promise<DownloadDirInfo> {
  return callAsync<DownloadDirInfo>((id) => window.OctoDeck!.chooseDownloadDir!(id), 120000)
}

export function nativeOpenWebSheet(url: string): void {
  if (!isNative()) return
  window.OctoDeck?.openWebSheet?.(url)
}

export function nativeOpenLinkSettings(): void {
  if (!isNative()) return
  window.OctoDeck?.openLinkSettings?.()
}

export interface NativeFeatures {
  accel_download: boolean
  background_keepalive: boolean
  link_takeover: boolean
  floating_window: boolean
  segments: number
  mirror?: string
  mirrorAuto?: boolean
  mirrorIndex?: number
  mirrorName?: string
  mirrorFastest?: string
  mirrorSources?: string[]
  overlayGranted: boolean
  ignoringBatteryOptimizations: boolean
}

export function nativeFeatures(): NativeFeatures | null {
  if (!isNative()) return null
  try {
    return JSON.parse(window.OctoDeck!.getFeatures?.() || 'null') as NativeFeatures
  } catch {
    return null
  }
}

export function nativeSetFeature(key: string, enabled: boolean): { ok: boolean; features?: NativeFeatures; message?: string } {
  try {
    return JSON.parse(window.OctoDeck?.setFeature?.(key, enabled) || '{"ok":false}')
  } catch {
    return { ok: false }
  }
}

export function nativeSetAccelSegments(value: number): void {
  window.OctoDeck?.setAccelSegments?.(value)
}

export function nativeSetDownloadMirror(prefix: string): { ok: boolean; features?: NativeFeatures; message?: string } {
  try {
    return JSON.parse(window.OctoDeck?.setDownloadMirror?.(prefix) || '{"ok":false}')
  } catch {
    return { ok: false }
  }
}

export function nativeSetDownloadMirrorAuto(enabled: boolean): { ok: boolean; features?: NativeFeatures; message?: string } {
  try {
    return JSON.parse(window.OctoDeck?.setDownloadMirrorAuto?.(enabled) || '{"ok":false}')
  } catch {
    return { ok: false }
  }
}

export function nativeSetMirrorSource(id: string): { ok: boolean; features?: NativeFeatures; message?: string } {
  try {
    return JSON.parse(window.OctoDeck?.setMirrorSource?.(id) || '{"ok":false}')
  } catch {
    return { ok: false }
  }
}

export function nativeRequestOverlayPermission(): void {
  window.OctoDeck?.requestOverlayPermission?.()
}

export function nativeRequestIgnoreBatteryOptimizations(): void {
  window.OctoDeck?.requestIgnoreBatteryOptimizations?.()
}

export interface DeviceCodeResponse {
  device_code: string
  user_code: string
  verification_uri: string
  expires_in: number
  interval: number
  error?: string
  error_description?: string
}

export interface DeviceTokenResponse {
  access_token?: string
  token_type?: string
  scope?: string
  error?: string
  error_description?: string
  interval?: number
}

export function nativeDeviceCode(clientId: string, scope: string): Promise<DeviceCodeResponse> {
  return callAsync<DeviceCodeResponse>((id) => window.OctoDeck!.deviceCode!(id, clientId, scope), 30000)
}

export function nativeDeviceToken(clientId: string, deviceCode: string): Promise<DeviceTokenResponse> {
  return callAsync<DeviceTokenResponse>((id) => window.OctoDeck!.deviceToken!(id, clientId, deviceCode), 30000)
}
